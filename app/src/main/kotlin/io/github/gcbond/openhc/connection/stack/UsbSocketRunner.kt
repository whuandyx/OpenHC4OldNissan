package io.github.gcbond.openhc.connection.stack

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.session.SessionAction
import io.github.gcbond.openhc.core.session.SessionChannel
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SessionLogic
import io.github.gcbond.openhc.core.session.SessionOutput
import io.github.gcbond.openhc.core.session.VideoWorkSession
import io.github.gcbond.openhc.platform.net.Ethernet
import io.github.gcbond.openhc.platform.net.EthernetEndpoint
import io.github.gcbond.openhc.platform.net.Ntb16
import io.github.gcbond.openhc.platform.net.stack.UserSpaceStack
import io.github.gcbond.openhc.platform.net.tcp.TcpState
import io.github.gcbond.openhc.platform.net.tcp.TcpTuple
import io.github.gcbond.openhc.platform.net.NtbPort
import io.github.gcbond.openhc.platform.net.NtbPortError
import io.github.gcbond.openhc.platform.net.NtbSendFailure
import java.io.Closeable
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 用**用户态协议栈**执行 [SessionLogic] 给出的 I/O 动作。
 *
 * 这是 [io.github.gcbond.openhc.core.session.SocketRunner] 的替代品，对外契约一致：
 * 都吃 [SessionLogic]、都吐 [SessionEvent]、都执行 [SessionAction]。
 * 区别只在底层：
 * ```
 * SocketRunner   → java.net（要内核网络栈、要 TUN 网卡、要配 IP 的权限）
 * UsbSocketRunner → 用户态 TCP + 直接收发 USB 网卡帧（不需要任何特权）
 * ```
 * 协议层（ReceiverSession 等）**一行都不用改**。
 *
 * ## 为什么不用 TUN
 * 普通应用没有 `CAP_NET_ADMIN`，不能给网卡配 IP（`ip addr add` 被拒，rk3399 实测）。
 * `VpnService` 能绕开这个限制，但部分安卓 4 车机没有可用的 VPN 授权页或 libcore 里没有 `Os` 接口。
 * 本类彻底绕开内核网络栈：ARP 自己答、TCP 握手自己完成、数据自己搬。
 *
 * ## 数据通路
 * ```
 * USB bulk-IN → NTB 拆包 → 以太网帧 → UserSpaceStack（ARP/IPv4/TCP）
 *   → 按 id 分派 → 音频/控制 SessionLogic.onData；视频 VideoWorkSession → 独立串行解包线程
 * 反方向：SessionAction.Write → UserSpaceStack → IPv4 包 → 以太网头 → NTB → USB bulk-OUT
 * ```
 *
 * ## 线程
 * - 一条**接收线程**：从 USB 读 NTB，拆出帧投递给协议线程；
 * - 一条**协议线程**：所有 [SessionLogic] 调用、协议栈推进、发包都在这里串行执行。
 * - 一条**视频线程**：仅执行独立的视频解包/解密，完成及错误回协议线程；不并发访问 DMSDP 音频状态。
 *
 * 协议层因此不需要考虑并发（和 SocketRunner 一样）。
 */
class UsbSocketRunner(
    private val session: SessionLogic,
    private val events: (SessionEvent) -> Unit,
    /**
     * 已经打开的 USB 网卡链路（[NtbPort] 由 NcmUsbLink 实现）。
     * 本类接管它的收发，但不负责打开和关闭。
     */
    private val link: NtbPort,
    private val carAddress: ByteArray,
    private val options: Options = Options(),
) : Closeable {

    class Options(
        val carMac: ByteArray = EthernetEndpoint.DEFAULT_CAR_MAC,
        val readBufferBytes: Int = 64 * 1024,
        val stopGraceMillis: Long = 3_000,
        val threadName: String = "openhc-usb-stack",
        val log: (String) -> Unit = {},
        /** 没有定时任务时协议线程多久醒一次（毫秒）。 */
        val idlePollMillis: Long = 20,
        /** 主动连接的超时（毫秒）。 */
        val connectTimeoutMillis: Long = 5_000,
        /** USB 读超时（毫秒）。 */
        val usbReadTimeoutMillis: Int = 500,
        /** 连续读错多少次算链路断开。 */
        val maxConsecutiveUsbErrors: Int = 25,
        /**
         * 刚开链路这段时间（毫秒）里 USB 读失败不算断链。
         *
         * 手机切进 NCM 后，数据口要先被 SET_INTERFACE 切到带端点的备用设置，端点才就绪；
         * 在这之前 bulk-IN 会一直立刻返回 -1。按 25 次 × 20ms 算，0.5 秒就"连续出错 25 次"，
         * 链路刚开就被误判成断了（实测日志里每次都是 0.58 秒后判定断开）。
         */
        val startupGraceMillis: Long = 5_000,
        /**
         * 连续出错至少要持续这么久（毫秒）才判链路断开。
         *
         * 光看次数不够：有的车机上 `bulkTransfer` 在「这段时间没有数据」时也会立刻返回 -1
         * （而不是等满超时），0.5 秒就凑满次数。次数和时长两个条件都满足才判死。
         */
        val minErrorDurationMillis: Long = 1_500,
        /** bulk-OUT 连续失败多少次才进入发送端点恢复/断链判定。 */
        val maxConsecutiveUsbSendErrors: Int = 25,
        /** bulk-OUT 连续失败至少持续这么久才进入发送端点恢复/断链判定。 */
        val minSendErrorDurationMillis: Long = 1_500,
        /** 单个以太网帧的上限（MTU 1500 足够，留些余量）。 */
        val maxFrameBytes: Int = 2048,
        /**
         * 接收线程与协议线程之间最多排队多少个以太网帧。
         *
         * 队列满时接收线程等待协议线程取走帧，不丢掉原始帧。结合 [maxQueuedFrameBytes]，
         * 这是 USB→TCP 的内存上限；TCP 自己的通告窗口仍由每条连接的 receive buffer 决定。
         */
        val maxQueuedFrames: Int = 256,
        /** 接收队列中原始以太网帧的字节上限。 */
        val maxQueuedFrameBytes: Int = 512 * 1024,
        /**
         * 待发 NTB 队列的上限（块数）。
         *
         * 发送在单独的线程上做，队列是协议线程和发送线程之间的缓冲。手机收得慢时队列会积压，
         * 积到上限后保留队首顺序，协议栈暂不移除新的包，等发送线程腾出空间；协议线程不调用
         * 或等待 USB 写入。一帧一块，投屏满速约 60 帧/秒，128 块相当于 2 秒的余量。
         */
        val maxQueuedBlocks: Int = 128,
        /** 单条 TCP 连接在发送缓冲满时保留的、尚未接受的 SessionAction.Write 字节上限。 */
        val maxPendingWriteBytes: Int = 256 * 1024,
        /** 视频完成、错误和 EOF 屏障使用的独立协议控制队列上限。 */
        val maxQueuedCriticalTasks: Int = 16,
    )

    /** 一个 [SessionAction] 分配的 id 对应什么。 */
    private sealed class Resource(val id: Int) {
        /** 一条已建立的 TCP 连接（服务端 accept 的或主动 connect 的）。 */
        class Tcp(id: Int, val tuple: TcpTuple, val channel: SessionChannel) : Resource(id) {
            var receivedBytes = 0L
            var lastReceivedAt = 0L
            var videoComplete: ((Exception?) -> List<SessionOutput>)? = null
            val progressPending = AtomicBoolean(false)
            /** 协议栈暂时没有发送缓冲空间时，按 SessionAction.Write 顺序保留的尾部。 */
            val pendingWrites = java.util.ArrayDeque<ByteArray>()
            var pendingWriteBytes = 0
        }

        /** 一个监听（[SessionAction.Listen]）。 */
        class Listen(id: Int, val channel: SessionChannel, val port: Int, val acceptId: Int) : Resource(id)

        /** 一个 UDP 绑定。 */
        class Udp(id: Int, val port: Int) : Resource(id)
    }

    /** 主动连接，等协议栈把它推进到 ESTABLISHED。 */
    private class PendingConnect(val id: Int, val tuple: TcpTuple, val startedAt: Long)

    private val endpoint = EthernetEndpoint(carAddress, options.carMac)
    private val stack = UserSpaceStack(carAddress)

    private val lock = Any()
    private val resources = LinkedHashMap<Int, Resource>()
    private val pendingConnects = LinkedHashMap<Int, PendingConnect>()

    /** 出向 UDP 的目标（[SessionAction.OpenUdp] 的 remoteHost:remotePort）。 */
    private val remoteUdpTargets = HashMap<Int, Pair<String, Int>>()

    /** 收到的以太网帧（接收线程 → 协议线程），容量按帧数和字节数双重限制。 */
    private val inboundFrameCapacity = options.maxQueuedFrames.coerceAtLeast(1)
    private val inboundByteCapacity = options.maxQueuedFrameBytes.coerceAtLeast(options.maxFrameBytes)
    private val inboundFrames = ArrayBlockingQueue<Frame>(inboundFrameCapacity)
    private val inboundQueueLock = Object()
    private var inboundQueuedBytes = 0
    private val inboundBackpressureReported = AtomicBoolean(false)
    /**
     * 视频 worker 的完成/错误/EOF 回调不能排在被 USB OUT 背压卡住的原始帧后面。
     * 这里仍只由协议线程执行任务，但允许它在协议线程看到 OUT 队列阻塞时优先取出；
     * 队列本身有界，满时会使 runner 进入明确的故障闸门，不让 worker 无限等待。
     */
    private val criticalTasks = ArrayDeque<(Long) -> List<SessionOutput>>()
    private val criticalTaskCapacity = options.maxQueuedCriticalTasks.coerceAtLeast(1)
    private val controlOverflowReported = AtomicBoolean(false)

    private val running = AtomicBoolean(true)
    private val terminated = CountDownLatch(1)
    private var started = false
    private var receiveThread: Thread? = null

    @Volatile
    private var loopThread: Thread? = null

    @Volatile
    var failure: Throwable? = null
        private set

    /** 链路是不是因为 USB 出错而断了。 */
    @Volatile
    var linkLost: Boolean = false
        private set

    val isTerminated: Boolean get() = terminated.count == 0L && videoWorker?.isTerminated != false

    /** 一块从 USB 读上来的帧；[task] 非空时是一个要在协议线程上执行的任务（不是网络数据）。 */
    private class Frame(
        val data: ByteArray,
        val length: Int,
        val task: ((Long) -> List<SessionOutput>)? = null,
    ) { val queuedAtNanos: Long = System.nanoTime() }

    // 计数，排查用。
    private val framesFromPhone = AtomicLong()
    private val framesToPhone = AtomicLong()
    private val malformedNtb = AtomicLong()
    private val handledFrames = AtomicLong()

    /** 交给会话的 UDP 数据报数（声音走 UDP 时能看出有没有到）。 */
    private val datagramCount = AtomicLong()

    /** NTB 发送序号；与 [sendLock] 一起保证按实际发送顺序递增。 */
    private val sequence = AtomicInteger(0)
    private val sendLock = Any()

    /** [deliverReceivedData] 复用的读缓冲和 TCP 资源快照（只在协议线程上用，不用加锁保护内容）。 */
    private val readBuffer = ByteArray(options.readBufferBytes)
    private val tcpSnapshot = ArrayList<Resource.Tcp>()
    @Volatile private var videoWorker: BoundedVideoWorker? = null

    /** 协议线程组好的 NTB，等 [sendLoop] 写进 USB；满时保留协议栈队首，不丢旧块。 */
    private val outboundBlocks = ArrayBlockingQueue<ByteArray>(options.maxQueuedBlocks.coerceAtLeast(1))
    /** 只在协议线程上读写；表示上一次尝试发送栈队首时出向队列已满。 */
    private var outboundBlocked = false
    private var sendThread: Thread? = null
    private val failedSends = AtomicLong()
    private val sendStallReported = AtomicBoolean(false)
    private val partialSendReported = AtomicBoolean(false)
    private val unknownSendReported = AtomicBoolean(false)
    private val rejectedBlocks = AtomicLong()
    private val outboundOverflowReported = AtomicBoolean(false)
    private val noPhoneDeferredReported = AtomicBoolean(false)

    /** IN/OUT 失败可能同时触发接口恢复；整个链路只允许一次 reclaim，避免交叉 release/claim。 */
    private val reclaimLock = Any()
    private var reclaimAttempted = false
    private var reclaimSucceeded = false
    private var reclaimGeneration = 0L

    // ------------------------------------------------------------------ 生命周期

    /** 启动接收线程和协议线程。只能调用一次。 */
    fun start() {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
        }
        val receiver = Thread({ receiveLoop() }, "${options.threadName}-usb")
        receiver.isDaemon = true
        receiveThread = receiver
        receiver.start()

        val protocol = Thread({ runLoop() }, options.threadName)
        protocol.isDaemon = true
        loopThread = protocol
        protocol.start()

        val sender = Thread({ sendLoop() }, "${options.threadName}-send")
        sender.isDaemon = true
        sendThread = sender
        sender.start()
    }

    /** 请求结束会话（非阻塞）。 */
    fun stop() {
        running.set(false)
        synchronized(inboundQueueLock) {
            inboundQueueLock.notifyAll()
        }
        // 队列满时不强行挤掉网络帧；runLoop 也会观察 running=false 并退出。
        inboundFrames.offer(Frame(STOP_MARKER, 0))
    }

    /**
     * 在协议线程上执行 [task]（例如 `session.sendInput(…)`），执行它返回的动作。参数是当前单调时钟毫秒。
     *
     * 和 [SocketRunner.submit] 同义：上层按当前走的是 TUN 还是用户态协议栈，挑一个执行器投任务即可。
     */
    fun submit(task: (Long) -> List<SessionOutput>) {
        enqueueTask(task, critical = false)
    }

    fun awaitTermination(timeoutMillis: Long): Boolean {
        val startedAt = System.nanoTime()
        if (!terminated.await(timeoutMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS)) return false
        val left = (timeoutMillis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)).coerceAtLeast(0)
        return videoWorker?.awaitReleased(left) ?: true
    }

    override fun close() {
        synchronized(lock) {
            if (!started) {
                started = true
                running.set(false)
                synchronized(inboundQueueLock) { inboundQueueLock.notifyAll() }
                terminated.countDown()
                return
            }
        }
        stop()
        if (Thread.currentThread() === loopThread) return
        if (!awaitTermination(options.stopGraceMillis)) options.log("协议线程没有按时结束")
        receiveThread?.let { thread ->
            try {
                thread.join(options.stopGraceMillis)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        // 发送线程用 200ms 轮询等队列，running=false 之后最多再跑一轮就退出。
        sendThread?.let { thread ->
            try {
                thread.join(options.stopGraceMillis)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        outboundBlocks.clear()
        synchronized(inboundQueueLock) {
            inboundFrames.clear()
            criticalTasks.clear()
            inboundQueuedBytes = 0
            inboundQueueLock.notifyAll()
        }
    }

    // ------------------------------------------------------------------ 接收线程

    /** 从 USB 读 NTB，拆出以太网帧投给协议线程。 */
    private fun receiveLoop() {
        val buffer = ByteArray(link.receiveSize)
        val sink = Ntb16.DatagramSink { frame, offset, length ->
            if (length <= 0) return@DatagramSink
            if (length > options.maxFrameBytes) return@DatagramSink
            framesFromPhone.incrementAndGet()
            // USB 缓冲马上会被下一次读复用；在取得队列额度后再复制，避免队列满时为每个
            // 回调额外分配一份原始帧。额度不足时等待协议线程消费，绝不丢掉 TCP 字节。
            enqueueInbound(frame, offset, length)
        }
        var consecutiveErrors = 0
        var firstErrorAt = 0L
        val startedAt = System.currentTimeMillis()
        var loggedFrames = 0L
        var loggedEmptyReads = 0L
        var loggedErrors = 0L
        var handledReclaimGeneration = 0L
        while (running.get()) {
            val count = try {
                link.receive(buffer, options.usbReadTimeoutMillis)
            } catch (e: Exception) {
                -1
            }
            if (count < 0) {
                if (loggedErrors++ % 50L == 0L) {
                    val why = (link as? NtbPortError)?.lastError
                    options.log("USB 读返回 $count（第 ${loggedErrors} 次），继续重试${if (why != null) "：$why" else ""}")
                }
                if (consecutiveErrors == 0) firstErrorAt = System.currentTimeMillis()
                consecutiveErrors++
                val nowMs = System.currentTimeMillis()
                // 两个条件都满足才算断链：出错次数够多，而且已经连续错了够久；刚开链路那段还额外给宽限期。
                // 只看次数会在 0.5 秒内判死（手机网卡刚切过来时读会一直立刻返回 -1）。
                val inStartupGrace = nowMs - startedAt < options.startupGraceMillis
                val lastedLongEnough = nowMs - firstErrorAt >= options.minErrorDurationMillis
                if (!inStartupGrace && lastedLongEnough && consecutiveErrors >= options.maxConsecutiveUsbErrors) {
                    // 判死之前先试一次把接口抢回来：车机上装了系统级投屏应用（sharedUserId=android.uid.system）
                    // 时，它不需要 USB 授权就能直接操作 usbfs，会在收发期间把数据口抢走。
                    // 抢得回来就接着跑，抢不回来才当链路真断了。
                    val reclaimGeneration = tryReclaimUsbInterface()
                    if (reclaimGeneration != null && reclaimGeneration > handledReclaimGeneration) {
                        handledReclaimGeneration = reclaimGeneration
                        options.log("USB 接口已重新初始化，继续收发")
                        consecutiveErrors = 0
                        firstErrorAt = 0L
                        continue
                    }
                    markUsbLinkLost(
                        "USB 读连续出错 $consecutiveErrors 次（持续 ${nowMs - firstErrorAt}ms），判定链路断开",
                    )
                    return
                }
                try {
                    Thread.sleep(20)
                } catch (e: InterruptedException) {
                    return
                }
                continue
            }
            consecutiveErrors = 0
            firstErrorAt = 0L
            if (count == 0) {
                // 读超时：手机还一个包都没发过来时，这个日志能区分"USB 没数据"和"解析丢了"。
                if (loggedEmptyReads++ % 20L == 0L) options.log("USB 读超时无数据（第 ${loggedEmptyReads} 次），已收帧 ${framesFromPhone.get()}")
                continue
            }
            if (loggedFrames == 0L) options.log("首次从 USB 读到 ${count} 字节")
            try {
                Ntb16.parse(buffer, 0, count, sink)
                if (framesFromPhone.get() > loggedFrames) {
                    loggedFrames = framesFromPhone.get()
                    if (loggedFrames <= 5L || loggedFrames % 200L == 0L) options.log("累计收到 $loggedFrames 个以太网帧")
                }
            } catch (e: MalformedMessageException) {
                // 单块坏数据只丢这一块，线程必须活着，否则整条链路会静默失效。
                if (malformedNtb.incrementAndGet() == 1L) options.log("收到格式不对的 NTB：${e.message}")
            } catch (e: Exception) {
                if (malformedNtb.incrementAndGet() == 1L) options.log("解析 NTB 出错：${describe(e)}")
            }
        }
    }

    /**
     * IN 与 OUT 共用的、最多一次的接口恢复。返回成功恢复的代数（可能由另一个线程完成）；
     * 失败后不再让另一条线程并发或重复抢接口。调用方每个代数只消费一次，后续再次失败直接断链。
     */
    private fun tryReclaimUsbInterface(): Long? = synchronized(reclaimLock) {
        if (!reclaimAttempted) {
            reclaimAttempted = true
            val errorPort = link as? NtbPortError
            reclaimSucceeded = if (errorPort == null) {
                false
            } else try {
                errorPort.reclaim()
            } catch (e: RuntimeException) {
                options.log("USB 接口恢复抛异常：${describe(e)}")
                false
            }
            if (reclaimSucceeded) reclaimGeneration++
        }
        if (reclaimSucceeded) reclaimGeneration else null
    }

    /** 结束 USB 链路并唤醒所有有界队列等待者；主动 stop 不调用此方法，避免误报断链。 */
    private fun markUsbLinkLost(reason: String, incident: String? = null) {
        if (!running.compareAndSet(true, false)) return
        linkLost = true
        // ConnectionController classifies runner termination from failure; a bare linkLost flag
        // would otherwise be reported as an ordinary user stop and skip the existing recovery
        // gate. Keep an earlier protocol exception if one already explains the termination.
        if (failure == null) failure = IOException(reason)
        incident?.let { options.log(it) }
        options.log(reason)
        synchronized(inboundQueueLock) { inboundQueueLock.notifyAll() }
        inboundFrames.offer(Frame(STOP_MARKER, 0))
    }

    // ------------------------------------------------------------------ 协议线程

    /**
     * 在接收队列有额度后复制并排入一个原始帧。
     *
     * 这是接收线程唯一的等待点；USB 读线程被背压时不再继续从端点取数据，也不会为了
     * 维持吞吐而丢掉一段可能仍在加密 TCP 流中的字节。等待带超时并检查 [running]，所以
     * stop/链路错误可以唤醒并收尾。
     */
    private fun enqueueInbound(source: ByteArray, offset: Int, length: Int): Boolean {
        synchronized(inboundQueueLock) {
            while (running.get() &&
                (inboundFrames.size >= inboundFrameCapacity ||
                    inboundQueuedBytes + length > inboundByteCapacity)
            ) {
                if (inboundBackpressureReported.compareAndSet(false, true)) {
                    options.log("incident:transport_inbound_backpressure")
                }
                try {
                    inboundQueueLock.wait(100L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            if (!running.get()) return false
            val copy = source.copyOfRange(offset, offset + length)
            // The size check and insertion are under the same monitor. The queue is bounded as
            // a second line of defence; offer cannot fail here unless a stop marker raced us.
            if (!inboundFrames.offer(Frame(copy, length))) return false
            inboundQueuedBytes += length
            return true
        }
    }

    /**
     * 排入协议任务但不在调用线程等待。
     *
     * 普通任务仍和网络帧共用 FIFO；视频 worker 的完成/错误/EOF 回调走独立的有界队列，
     * 由协议线程优先处理，避免 OUT 队列背压时 worker 线程反过来堵住协议线程。
     */
    private fun enqueueTask(task: (Long) -> List<SessionOutput>, critical: Boolean): Boolean {
        if (critical) {
            val accepted = synchronized(inboundQueueLock) {
                if (!running.get() || criticalTasks.size >= criticalTaskCapacity) {
                    false
                } else {
                    criticalTasks.addLast(task)
                    true
                }
            }
            if (!accepted && running.get()) {
                // 关键回调不能静默丢掉；容量耗尽时结束当前 runner，交给上层既有恢复路径。
                failCriticalTaskQueue("视频完成/错误/EOF 控制队列已满")
            }
            return accepted
        }

        val accepted = synchronized(inboundQueueLock) {
            // 主线程/UI 不应因 USB 接收背压无限等待；offer 失败就是明确拒绝。
            running.get() && inboundFrames.offer(Frame(STOP_MARKER, 0, task))
        }
        if (!accepted && running.get() && controlOverflowReported.compareAndSet(false, true)) {
            options.log("incident:transport_control_overflow")
            options.log("协议控制任务队列已满，拒绝新的非关键任务")
        }
        return accepted
    }

    /** 关键回调不能静默丢弃；队列满时终止当前 runner 并唤醒所有有界等待者。 */
    private fun failCriticalTaskQueue(reason: String) {
        if (!running.compareAndSet(true, false)) return
        if (failure == null) failure = IllegalStateException(reason)
        options.log("incident:transport_control_overflow")
        options.log(reason)
        synchronized(inboundQueueLock) { inboundQueueLock.notifyAll() }
        inboundFrames.offer(Frame(STOP_MARKER, 0))
    }

    private fun submitCritical(task: (Long) -> List<SessionOutput>): Boolean =
        enqueueTask(task, critical = true)

    /** 协议线程取走一个队列项后归还其帧额度。 */
    private fun releaseInbound(frame: Frame) {
        synchronized(inboundQueueLock) {
            if (frame.length > 0) inboundQueuedBytes = (inboundQueuedBytes - frame.length).coerceAtLeast(0)
            inboundQueueLock.notifyAll()
        }
    }

    private fun runLoop() {
        try {
            execute(session.start(now()))
            var reportedAt = System.nanoTime()
            var maxQueueWait = 0L
            var maxWork = 0L
            var audioReportedAt = reportedAt
            while (!session.isEnded && running.get()) {
                // A video completion/error/EOF callback is independent of later raw frames and
                // must be able to break the OUT-backpressure cycle. It is still executed here,
                // on the one protocol thread, so TCP/session state remains serialized.
                val criticalPending = synchronized(inboundQueueLock) {
                    criticalTasks.peekFirst()
                }
                val hasOutboundPending = stack.peekOutboundPacket() != null
                val queuedHead = if (hasOutboundPending) inboundFrames.peek() else null
                val blockedByOutbound = outboundBlocked && hasOutboundPending && queuedHead?.task == null
                // Preserve ordinary TCP/control FIFO while the protocol is making progress. If
                // OUT is blocked behind a raw frame, a video completion/error/EOF callback may
                // overtake only that later raw frame to break the backpressure cycle.
                val criticalTask = if (criticalPending != null &&
                    (blockedByOutbound || inboundFrames.isEmpty())
                ) {
                    synchronized(inboundQueueLock) {
                        if (criticalTasks.isEmpty()) null else criticalTasks.removeFirst()
                    }
                } else null
                // If a USB OUT queue is full, leave the TCP stack's first packet in place and
                // do not consume a later raw frame that could generate output behind it. Normal
                // tasks remain in that FIFO; critical video callbacks are handled above.
                val frame = if (criticalTask != null) {
                    null
                } else {
                    if (blockedByOutbound) {
                        try { Thread.sleep(options.idlePollMillis.coerceAtLeast(1L)) } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                        null
                    } else {
                        inboundFrames.poll(waitMillis(), TimeUnit.MILLISECONDS)
                    }
                }
                val workAt = System.nanoTime()
                if (frame != null) {
                    releaseInbound(frame)
                    maxQueueWait = maxOf(maxQueueWait, workAt - frame.queuedAtNanos)
                }
                if (!running.get() && criticalTask == null &&
                    (frame == null || (frame.length == 0 && frame.task == null))) break
                if (criticalTask != null) {
                    execute(criticalTask(now()))
                } else if (frame != null) {
                    val task = frame.task
                    if (task != null) {
                        execute(task(now()))
                    } else if (frame.length > 0) {
                        handleFrame(frame)
                    }
                }
                tick()

                val due = session.nextTickAtMillis
                if (!session.isEnded && due != null && now() >= due) {
                    execute(session.onTick(now()))
                }
                val finishedAt = System.nanoTime()
                maxWork = maxOf(maxWork, finishedAt - workAt)
                if (finishedAt - reportedAt >= 2_000_000_000L) {
                    options.log("USB 调度：待处理 ${inboundFrames.size} 帧，排队最大 ${maxQueueWait / 1_000_000}ms，" +
                        "单轮工作最大 ${maxWork / 1_000_000}ms，待发 ${outboundBlocks.size} 块")
                    reportedAt = finishedAt
                    maxQueueWait = 0
                    maxWork = 0
                }
                if (finishedAt - audioReportedAt >= 5_000_000_000L) {
                    videoWorker?.let { options.log(it.diagnostic()) }
                    val audio = synchronized(lock) {
                        resources.values.filterIsInstance<Resource.Tcp>().filter { it.channel == SessionChannel.AUDIO }
                    }
                    for (resource in audio) {
                        val connection = stack.connectionByTuple(resource.tuple) ?: continue
                        val idle = if (resource.lastReceivedAt == 0L) -1L else now() - resource.lastReceivedAt
                        options.log("音频 TCP 接收：累计 ${resource.receivedBytes} 字节，距上次数据 ${idle}ms，" +
                            "状态 ${connection.state}，重组缓存 ${connection.bufferedForWindow()} 字节")
                    }
                    audioReportedAt = finishedAt
                }
            }
        } catch (t: Throwable) {
            if (failure == null) failure = t
            options.log("协议线程意外结束：${describe(t)}")
        } finally {
            try {
                // 先结束媒体会话，使正在执行的旧视频任务不能再投递到下一次投屏。
                try { execute(session.stop(now())) } catch (_: Exception) { }
                running.set(false)
                videoWorker?.close()
                if (videoWorker?.awaitReleased(options.stopGraceMillis) == false) {
                    options.log("视频解包线程没有按时退出，保留未收尾状态，禁止作为已释放执行器重连")
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                options.log("等待视频解包线程退出被中断，按实际线程状态判断收尾")
            } finally {
                running.set(false)
                synchronized(inboundQueueLock) { inboundQueueLock.notifyAll() }
                videoWorker?.close()
                terminated.countDown()
            }
        }
    }

    private fun waitMillis(): Long {
        val sessionDue = session.nextTickAtMillis
        val stackDue = stack.nextTimeoutMillis()
        val due = listOfNotNull(sessionDue, stackDue).minOrNull() ?: return options.idlePollMillis
        return (due - now()).coerceIn(0, options.idlePollMillis)
    }

    /** 处理一个收到的以太网帧。 */
    private fun handleFrame(frame: Frame) {
        val handled = handledFrames.incrementAndGet()
        try {
            val result = endpoint.handleFromPhone(frame.data, 0, frame.length, endpointOutput)
            // 只在前 20 帧打明细（握手那几帧，排查最有用）。以前条件是「非 ARP 忽略就打」，等于每个 TCP
            // 数据帧都打一条：投屏时每秒几十帧，日志刷爆 logcat（chatty 开始丢日志）、还要写诊断文件，
            // 协议线程被拖慢，画面跟着卡。后面的帧只走计数器，见 receiveLoop 的「累计收到」。
            if (handled <= 20L) {
                options.log("收到帧：${describeFrame(frame)} → $result")
            }
        } catch (e: Exception) {
            options.log("处理帧出错：${describe(e)}")
        }
        // runLoop 随后统一 tick/drain；避免每个以太网帧扫描、交付整张资源表两次。
    }

    /** 帧的类型摘要，排查用（不解析内容，只看以太网类型和 IP 协议号）。 */
    private fun describeFrame(frame: Frame): String {
        if (frame.length < Ethernet.HEADER_LENGTH) return "太短(${frame.length})"
        val type = ((frame.data[12].toInt() and 0xFF) shl 8) or (frame.data[13].toInt() and 0xFF)
        val base = "len=${frame.length} etherType=0x${Integer.toHexString(type)}"
        if (type == 0x0806 && frame.length >= Ethernet.HEADER_LENGTH + 28) {
            val arp = Ethernet.HEADER_LENGTH
            fun ip(at: Int) = (0..3).joinToString(".") { (frame.data[arp + at + it].toInt() and 0xFF).toString() }
            val op = ((frame.data[arp + 6].toInt() and 0xFF) shl 8) or (frame.data[arp + 7].toInt() and 0xFF)
            return "$base ARP op=$op sender=${ip(14)} target=${ip(24)}" +
                " targetMacOk=${frame.data[arp + 18] != 0.toByte() || frame.data[arp + 19] != 0.toByte()}"
        }
        if (type != 0x0800 || frame.length < Ethernet.HEADER_LENGTH + 20) return base
        val ip = Ethernet.HEADER_LENGTH
        val protocol = frame.data[ip + 9].toInt() and 0xFF
        val src = (0..3).joinToString(".") { (frame.data[ip + 12 + it].toInt() and 0xFF).toString() }
        val dst = (0..3).joinToString(".") { (frame.data[ip + 16 + it].toInt() and 0xFF).toString() }
        return "$base ip $src -> $dst proto=$protocol"
    }

    /** [EthernetEndpoint] 的处理结果去处。 */
    private val endpointOutput = object : EthernetEndpoint.Output {
        override fun sendToPhone(frame: ByteArray, offset: Int, length: Int) {
            sendEthernetFrame(frame, offset, length)
        }

        override fun deliverToTunnel(packet: ByteArray, offset: Int, length: Int) {
            // TUN 的替代品就是用户态协议栈：把 IPv4 包直接交给它。
            stack.onIpv4Packet(packet, offset, length, now())
        }
    }

    /** 协议线程每次循环：推进栈定时器、检查主动连接、搬运数据。 */
    private fun tick() {
        val nowMillis = now()
        stack.onTick(nowMillis)
        flushPendingWrites(nowMillis)
        checkPendingConnects(nowMillis)
        drainStack(nowMillis)
    }

    /** 把协议栈攒下的输出全部送出去，并把收到的数据交给会话。 */
    private fun drainStack(nowMillis: Long) {
        // 1. 栈里待发的 IP 包 → 加以太网头发出去。
        drainOutboundPackets()

        // 2. 新完成的入向连接 → 通知会话"accept 到一条"。
        while (true) {
            val connection = stack.acceptTcp() ?: break
            val listener = findListenByPort(connection.tuple.localPort)
            if (listener == null) {
                options.log("accept 到连接但找不到对应监听（端口 ${connection.tuple.localPort}），丢弃")
                stack.closeTcp(connection.tuple, nowMillis)
                continue
            }
            synchronized(lock) {
                resources[listener.acceptId] = Resource.Tcp(listener.acceptId, connection.tuple, listener.channel)
            }
            val remote = TcpTuple.formatAddress(connection.tuple.remoteAddress)
            execute(session.onAccepted(listener.acceptId, remote, nowMillis))
        }

        // 3. 已建立连接上收到的数据 → 交给会话。
        deliverReceivedData(nowMillis)

        // 3b. 收到的 UDP 数据报 → 交给会话。声音（老鸿蒙走 UDP）和保活都靠它，少了就是「连上了没声音」。
        deliverDatagrams(nowMillis)

        // 4. 栈里已关闭的连接 → 通知会话。
        // 带上原因（RST / 重传耗尽 / 挥手完成 / TIME_WAIT 到期）：以前只通知「关了一条」，
        // 「连上一会儿自己断」时完全看不出是手机主动断、还是我们的包没发出去、还是保活判死。
        for (closed in stack.takeClosedConnections()) {
            val id = findTcpId(closed.tuple) ?: continue
            val resource = synchronized(lock) { resources[id] } as? Resource.Tcp ?: continue
            notifyTcpClosed(resource, closed.reason, nowMillis)
        }
        // read() may have emitted a window-update ACK while delivering data above.
        drainOutboundPackets()
    }

    /**
     * 以协议栈队首为准把 IPv4 包交给有限的 USB FIFO。
     *
     * 成功后才从栈中移除；如果 USB FIFO 满，队首仍留在栈里，下一轮重试。这样既不丢
     * 加密 TCP 字节，也不需要协议线程等待 [NtbPort.send]。
     */
    private fun drainOutboundPackets() {
        outboundBlocked = false
        while (true) {
            val packet = stack.peekOutboundPacket() ?: return
            when (sendIpPacket(packet)) {
                SendResult.SENT, SendResult.DROPPED -> stack.removeOutboundPacket()
                SendResult.DEFERRED -> return
            }
        }
    }

    /** 从资源表移除是一次性的关闭闸门，FIN 与后续挥手完成不能重复通知会话。 */
    private fun notifyTcpClosed(resource: Resource.Tcp, reason: String, nowMillis: Long) {
        val removed = synchronized(lock) {
            if (resources[resource.id] !== resource) false else { resources.remove(resource.id); true }
        }
        if (!removed) return
        options.log("连接已关闭（${resource.channel}）—— ${resource.tuple}：$reason")
        val worker = videoWorker.takeIf { resource.channel == SessionChannel.VIDEO }
        val deferred = worker?.fence {
            if (running.get()) submitCritical { session.onClosed(resource.id, it) }
        } == true
        if (!deferred) {
            // worker 错误完成可能还排在协议队列中，不能先用 EOF 关闭端点、吞掉真正的解包错误。
            val error = worker?.failure
            if (error != null) failVideo(resource, error, nowMillis)
            else execute(session.onClosed(resource.id, nowMillis))
        }
    }

    private fun failVideo(resource: Resource.Tcp, error: Throwable, nowMillis: Long) {
        val exception = error as? Exception ?: IllegalStateException("视频解包线程异常：${describe(error)}", error)
        execute(resource.videoComplete?.invoke(exception)
            ?: session.onIoError(resource.id, exception.message ?: "视频解包线程异常", nowMillis))
    }

    /** 把各条连接上收到的数据交给会话。 */
    private fun deliverReceivedData(nowMillis: Long) {
        // 复用同一块读缓冲：以前每帧都新建 64KB 数组（投屏 30+ 帧/秒 ≈ 每秒 2MB），
        // GC 一忙画面就卡、就不跟手。这里只分配一次，后面一直用它。
        val buffer = readBuffer
        // 资源表可能在这个线程之外被改（execute 里 accept 新连接），先取一份快照，但快照列表也复用。
        val tcpResources: List<Resource.Tcp>
        synchronized(lock) {
            tcpSnapshot.clear()
            for (resource in resources.values) {
                if (resource is Resource.Tcp) tcpSnapshot.add(resource)
            }
            tcpResources = tcpSnapshot
        }
        for (resource in tcpResources) {
            val connection = stack.connectionByTuple(resource.tuple) ?: continue
            while (true) {
                val count = connection.read(buffer)
                if (count <= 0) break
                resource.receivedBytes += count
                resource.lastReceivedAt = nowMillis
                // 只有真的读满整块时才复制：短读直接用 copyOf(count)，和以前行为一致。
                val data = if (count == buffer.size) buffer.copyOf() else buffer.copyOf(count)
                val work = if (resource.channel == SessionChannel.VIDEO) {
                    (session as? VideoWorkSession)?.prepareVideoWork(resource.id, data, 0, data.size)
                } else null
                if (work != null) {
                    resource.videoComplete = work.complete
                    val worker = videoWorker ?: BoundedVideoWorker("${options.threadName}-video",
                        onUnexpectedFailure = { error ->
                            if (running.get()) submitCritical { failVideo(resource, error, it); emptyList() }
                        },
                    ).also {
                        videoWorker = it
                        options.log("独立视频解包线程已启动；音频与控制保持协议线程串行处理")
                    }
                    val complete = work.complete
                    if (!worker.offer(data.size, work.process) { error ->
                            // One pending progress drain per endpoint. Clear before reading so
                            // a worker racing the drain can schedule another. Never fold errors or FIN.
                            val merge = error == null && work.cumulativeProgress
                            if (running.get() && (!merge || !resource.progressPending.getAndSet(true))) {
                                submitCritical {
                                    if (merge) resource.progressPending.set(false)
                                    complete(error)
                                }
                            }
                        }) {
                        // 加密字节流不能丢任意块后继续解析；容量超限明确结束，由既有恢复策略处理。
                        val reason = worker.failure?.let { "视频解包线程已失败：${describe(it)}" } ?: "视频解包队列超限"
                        options.log("$reason，结束本次连接以避免破坏字节流")
                        val error = worker.failure
                        if (error != null) failVideo(resource, error, nowMillis)
                        else execute(session.onIoError(resource.id, reason, nowMillis))
                        return
                    }
                } else execute(session.onData(resource.id, data, 0, data.size, nowMillis))
            }
            // FIN 是读方向 EOF，不必等到整个 TCP 挥手完成才通知；此前一直滞留在 CLOSE_WAIT。
            if (connection.peerFinReceived) {
                stack.closeTcp(resource.tuple, nowMillis)
                notifyTcpClosed(resource, "收到 FIN，已读完此前数据", nowMillis)
            }
        }
    }

    /**
     * 把用户态栈收到的 UDP 数据报交给会话。
     *
     * 会话里有两类 UDP 端点：保活（[SessionAction.OpenUdp]，绑的是我们自己分配的本地端口）和
     * 音频（[SessionAction.BindUdp]，老鸿蒙手机走 UDP 送声音）。两者都按**本地端口**对应回 id，
     * 找不回的说明是没人要的包，直接丢。
     */
    private fun deliverDatagrams(nowMillis: Long) {
        val datagrams = stack.takeDatagrams()
        if (datagrams.isEmpty()) return
        for (datagram in datagrams) {
            val id = findUdpIdByPort(datagram.destinationPort)
            if (id == null) {
                options.log("收到 UDP 数据报但找不到对应绑定（端口 ${datagram.destinationPort}），丢弃")
                continue
            }
            datagramCount.incrementAndGet()
            execute(session.onDatagram(id, datagram.payload, 0, datagram.payload.size, nowMillis))
        }
    }

    /** 按本地端口找 UDP 端点 id。 */
    private fun findUdpIdByPort(port: Int): Int? = synchronized(lock) {
        resources.values.filterIsInstance<Resource.Udp>().firstOrNull { udp -> udp.port == port }?.id
    }

    /** 主动连接建立或超时。 */
    private fun checkPendingConnects(nowMillis: Long) {
        val established = ArrayList<PendingConnect>()
        for (pending in synchronized(lock) { pendingConnects.values.toList() }) {
            when (stack.stateOf(pending.tuple)) {
                TcpState.ESTABLISHED -> established.add(pending)
                null -> {
                    synchronized(lock) { pendingConnects.remove(pending.id) }
                    execute(session.onIoError(pending.id, "连接已关闭", nowMillis))
                }
                else -> if (nowMillis - pending.startedAt > options.connectTimeoutMillis) {
                    synchronized(lock) { pendingConnects.remove(pending.id) }
                    execute(session.onIoError(pending.id, "连接超时", nowMillis))
                }
            }
        }
        for (pending in established) {
            synchronized(lock) { pendingConnects.remove(pending.id) }
            execute(session.onConnected(pending.id, nowMillis))
        }
    }

    // ------------------------------------------------------------------ 发送

    /** 把一个 IPv4 包加以太网头发出去。 */
    private enum class SendResult { SENT, DEFERRED, DROPPED }

    private fun sendIpPacket(packet: ByteArray): SendResult {
        // 在包前面腾出以太网头的位置，让 EthernetEndpoint 填。
        val framed = ByteArray(Ethernet.HEADER_LENGTH + packet.size)
        System.arraycopy(packet, 0, framed, Ethernet.HEADER_LENGTH, packet.size)
        return when (endpoint.wrapForPhone(framed, Ethernet.HEADER_LENGTH, packet.size)) {
            EthernetEndpoint.Outbound.WRAPPED -> {
                noPhoneDeferredReported.set(false)
                val length = endpoint.frameLength(framed, Ethernet.HEADER_LENGTH)
                if (length <= 0 || length > options.maxFrameBytes) {
                    options.log("出向帧长度非法（$length），已丢弃")
                    SendResult.DROPPED
                } else {
                    val blockLength = Ntb16.blockLength(link.outLayout, length, link.zlpPacketSize)
                    if (blockLength > link.maxOutBlockLength) {
                        options.log("帧太长，组出来的 NTB 超过手机能收的上限（$length 字节 → $blockLength），已丢弃")
                        SendResult.DROPPED
                    } else if (sendEthernetFrame(framed, 0, length)) SendResult.SENT else SendResult.DEFERRED
                }
            }
            EthernetEndpoint.Outbound.NO_PHONE_YET ->
                SendResult.DEFERRED.also {
                    if (noPhoneDeferredReported.compareAndSet(false, true)) {
                        options.log("还不知道手机的 MAC，暂缓一个出向包")
                    }
                }
            EthernetEndpoint.Outbound.DROPPED ->
                SendResult.DROPPED.also { options.log("出向包格式不对，已丢弃") }
        }
    }

    /**
     * 一个以太网帧 → 一块 NTB → 交给发送线程。
     *
     * **NTB 头必须由 [Ntb16.frameInPlace] 写**：签名、块长度、序号、NDP16 都在里面，
     * 只把数据拷进去、头留 0 的话手机收到会当垃圾丢掉（ARP 应答发不出去就是这么来的）。
     * 序号在组帧时（协议线程上，[sendLock] 里）就取，保证和实际发送顺序一致。
     *
     * **写 USB 不在协议线程上做**：`bulkTransfer` 是同步的，OUT 端点一忙（手机收得慢、端点 NAK）
     * 就要等到超时才返回。以前它直接在这里调，整个协议线程跟着停——读帧、推进栈、跑保活全停，
     * 表现就是画面卡住不跟手，停够 10 秒保活判死、连接自己断掉。现在只组帧入队，由 [sendLoop]
     * 那条线程去写；队列满时保留协议栈的队首，等待下轮腾出空间，绝不删除已经排队的旧块。
     */
    private fun sendEthernetFrame(frame: ByteArray, offset: Int, length: Int): Boolean {
        if (length <= 0 || length > options.maxFrameBytes) return false
        val layout = link.outLayout
        val block = Ntb16.blockLength(layout, length, link.zlpPacketSize)
        if (block > link.maxOutBlockLength) {
            options.log("帧太长，组出来的 NTB 超过手机能收的上限（$length 字节 → $block），已丢弃")
            return false
        }
        val buffer = ByteArray(block)
        System.arraycopy(frame, offset, buffer, layout.datagramOffset, length)
        // 队列满时不阻塞、不丢队首；调用方会保留协议栈里的当前包，下一轮重试。
        val queued = synchronized(sendLock) {
            val number = sequence.get()
            Ntb16.frameInPlace(buffer, layout, length, number, link.zlpPacketSize)
            if (outboundBlocks.offer(buffer)) {
                sequence.incrementAndGet()
                true
            } else false
        }
        if (!queued) {
            rejectedBlocks.incrementAndGet()
            outboundBlocked = true
            if (outboundOverflowReported.compareAndSet(false, true)) {
                options.log("incident:transport_outbound_overflow")
                options.log("USB 出向队列已满，保持 TCP/控制包 FIFO，等待发送线程腾出空间")
            }
            return false
        }
        return true
    }

    /**
     * 发送线程：把协议线程组好的 NTB 写进 USB。
     *
     * 单独一条线程的意义见 [sendEthernetFrame]：`bulkTransfer` 是同步的，不能占着协议线程。
     */
    private fun sendLoop() {
        val startedAtNanos = System.nanoTime()
        var consecutiveFailures = 0
        var firstFailureAtNanos = 0L
        var handledReclaimGeneration = 0L
        while (running.get()) {
            val block = try {
                outboundBlocks.poll(200, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                return
            } ?: continue
            var sent = false
            while (running.get() && !sent) {
                sent = try {
                    link.send(block, block.size, SEND_TIMEOUT_MILLIS)
                } catch (e: Exception) {
                    options.log("发帧出错：${describe(e)}")
                    false
                }
                if (sent) {
                    // 只有整块成功发出后才清连续失败；累计失败保留作诊断。
                    consecutiveFailures = 0
                    firstFailureAtNanos = 0L
                    break
                }

                val sendFailure = (link as? NtbPortError)?.lastSendFailure
                when (sendFailure) {
                    NtbSendFailure.PARTIAL -> {
                        // 端点已经消费了前缀，不能重发整块 NTB。让既有连接收尾/有界恢复
                        // 接管，不自动切换 USB 模式，也不把损坏块留在重试环里。
                        if (partialSendReported.compareAndSet(false, true)) {
                            options.log("incident:transport_usb_partial_write")
                        }
                        markUsbLinkLost("USB OUT 短写（${block.size} 字节），放弃整块重试")
                        break
                    }
                    NtbSendFailure.UNKNOWN -> {
                        // 负值/异常没有告诉我们 USB 是否已消费前缀；整块重发同样可能重复
                        // 发送数据，所以不能把它当作暂时 NAK 继续试。
                        if (unknownSendReported.compareAndSet(false, true)) {
                            options.log("incident:transport_usb_unknown_write")
                        }
                        markUsbLinkLost("USB OUT 传输状态未知（${block.size} 字节），放弃整块重试")
                        break
                    }
                    else -> Unit
                }

                // 保留当前队首并重试；后续块不能越过它，避免 TCP/控制包乱序或静默丢失。
                val failures = failedSends.incrementAndGet()
                val nowNanos = System.nanoTime()
                if (consecutiveFailures == 0) firstFailureAtNanos = nowNanos
                consecutiveFailures++
                val failureDurationMs = TimeUnit.NANOSECONDS.toMillis(
                    (nowNanos - firstFailureAtNanos).coerceAtLeast(0L),
                )
                val sinceStartMs = TimeUnit.NANOSECONDS.toMillis(
                    (nowNanos - startedAtNanos).coerceAtLeast(0L),
                )
                val lastedLongEnough = failureDurationMs >= options.minSendErrorDurationMillis
                val inStartupGrace = sinceStartMs < options.startupGraceMillis
                if (!inStartupGrace && lastedLongEnough &&
                    consecutiveFailures >= options.maxConsecutiveUsbSendErrors.coerceAtLeast(1)
                ) {
                    val reclaimGeneration = tryReclaimUsbInterface()
                    if (reclaimGeneration != null && reclaimGeneration > handledReclaimGeneration) {
                        handledReclaimGeneration = reclaimGeneration
                        options.log("USB 接口已重新初始化，发送继续")
                        consecutiveFailures = 0
                        firstFailureAtNanos = 0L
                        continue
                    }
                    if (sendStallReported.compareAndSet(false, true)) {
                        options.log("incident:transport_send_stall")
                    }
                    markUsbLinkLost(
                        "USB OUT 连续失败 $consecutiveFailures 次（持续 ${failureDurationMs}ms），判定链路断开",
                    )
                    break
                }
                if (failures % 50L == 1L) {
                    options.log("发帧失败（${block.size} 字节），保持队首重试；累计失败 $failures 次")
                }
                try {
                    Thread.sleep(SEND_RETRY_BACKOFF_MILLIS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
            if (sent) framesToPhone.incrementAndGet()
        }
    }

    // ------------------------------------------------------------------ 动作执行

    private fun execute(outputs: List<SessionOutput>) {
        for (output in outputs) {
            when (output) {
                is SessionAction.Listen -> listen(output)
                is SessionAction.Connect -> connect(output)
                is SessionAction.Write -> write(output)
                is SessionAction.Close -> closeResource(output.id)
                is SessionAction.OpenUdp -> openUdp(output)
                is SessionAction.BindUdp -> bindUdp(output)
                is SessionAction.SendDatagram -> sendDatagram(output)
                is SessionAction.SendDatagramTo -> sendDatagramTo(output)
                is SessionEvent -> deliver(output)
            }
        }
    }

    private fun deliver(event: SessionEvent) {
        try {
            events(event)
        } catch (e: Exception) {
            options.log("事件回调抛出异常（${describe(e)}），已忽略")
        }
    }

    private fun listen(action: SessionAction.Listen) {
        // 会话里 AUTH / DMSDP / 麦克风的监听都是 port = 0（要系统分配），
        // 内核版由 ServerSocket.localPort 回报；这里必须用用户态栈分配出的实际端口，
        // 否则 0 会一路传下去（曾经直接 require 失败，报"端口非法: 0"）。
        val port = stack.listenTcp(action.port)
        synchronized(lock) {
            resources[action.id] = Resource.Listen(action.id, action.channel, port, action.acceptId)
        }
        execute(session.onListening(action.id, port, now()))
    }

    private fun connect(action: SessionAction.Connect) {
        val address = ipv4ToInt(action.host)
        if (address == null) {
            execute(session.onIoError(action.id, "连接目标地址不合法：${action.host}", now()))
            return
        }
        val connection = stack.connectTcp(address, action.port, now())
        if (connection == null) {
            execute(session.onIoError(action.id, "连接 ${action.host}:${action.port} 失败：连接数已满", now()))
            return
        }
        synchronized(lock) {
            resources[action.id] = Resource.Tcp(action.id, connection.tuple, action.channel)
            pendingConnects[action.id] = PendingConnect(action.id, connection.tuple, now())
        }
    }

    private fun write(action: SessionAction.Write) {
        val resource = synchronized(lock) { resources[action.id] } as? Resource.Tcp ?: return
        if (action.bytes.isEmpty()) return
        if (resource.pendingWrites.isNotEmpty()) {
            queuePendingWrite(resource, action.bytes)
            return
        }
        val nowMillis = now()
        val accepted = stack.writeTcp(resource.tuple, action.bytes, 0, action.bytes.size, nowMillis)
        if (accepted < action.bytes.size) {
            queuePendingWrite(resource, action.bytes.copyOfRange(accepted.coerceAtLeast(0), action.bytes.size))
        }
    }

    /**
     * 把一次没有被 TCP 发送缓冲完全接受的 Write 保存在该连接自己的 FIFO 中。
     *
     * SessionAction.Write 是线上字节流的一部分，不能像视频帧那样丢掉尾部；但协议线程
     * 也不能为了等 ACK 而阻塞。下一次 tick 在 ACK 释放空间后继续写入。
     */
    private fun queuePendingWrite(resource: Resource.Tcp, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        if (resource.pendingWriteBytes + bytes.size > options.maxPendingWriteBytes) {
            options.log("incident:transport_write_backpressure")
            options.log("TCP 发送缓冲已满，保留字节超过上限（${options.maxPendingWriteBytes}），结束连接")
            // 超过上限时不再接受更多线上字节；显式交给会话处理错误，避免静默截断。
            execute(session.onIoError(resource.id, "TCP 发送缓冲已满", now()))
            return
        }
        resource.pendingWrites.addLast(bytes)
        resource.pendingWriteBytes += bytes.size
    }

    /** 在 ACK 到达后按连接及每条连接内部 FIFO 继续发送暂存尾部。 */
    private fun flushPendingWrites(nowMillis: Long) {
        val resourcesSnapshot = synchronized(lock) {
            resources.values.filterIsInstance<Resource.Tcp>().toList()
        }
        for (resource in resourcesSnapshot) {
            while (resource.pendingWrites.isNotEmpty()) {
                val bytes = resource.pendingWrites.peekFirst() ?: break
                val accepted = stack.writeTcp(resource.tuple, bytes, 0, bytes.size, nowMillis)
                if (accepted <= 0) break
                if (accepted == bytes.size) {
                    resource.pendingWrites.removeFirst()
                    resource.pendingWriteBytes -= bytes.size
                } else {
                    val rest = bytes.copyOfRange(accepted, bytes.size)
                    resource.pendingWrites.removeFirst()
                    resource.pendingWrites.addFirst(rest)
                    resource.pendingWriteBytes -= accepted
                    break
                }
            }
        }
    }

    private fun openUdp(action: SessionAction.OpenUdp) {
        // 用户态栈统一按"绑本地端口"处理，发送时再指定目标。
        val port = stack.bindUdp(0)
        synchronized(lock) { resources[action.id] = Resource.Udp(action.id, port) }
        remoteUdpTargets[action.id] = action.remoteHost to action.remotePort
    }

    private fun bindUdp(action: SessionAction.BindUdp) {
        val port = stack.bindUdp(action.localPort)
        synchronized(lock) { resources[action.id] = Resource.Udp(action.id, port) }
        options.log("绑 UDP 端口 ${action.localHost}:$port（${action.channel.name}）")
        execute(session.onListening(action.id, port, now()))
    }

    private fun sendDatagram(action: SessionAction.SendDatagram) {
        val resource = synchronized(lock) { resources[action.id] } as? Resource.Udp ?: return
        val target = remoteUdpTargets[action.id]
        if (target == null) {
            options.log("UDP 发送缺少目标地址（id=${action.id}）")
            return
        }
        val address = ipv4ToInt(target.first) ?: return
        stack.sendUdp(address, target.second, resource.port, action.bytes)
        drainOutboundPackets()
    }

    /** 往指定地址发一个 UDP 数据报（socket 是 bind 出来的，目标逐包给）。 */
    private fun sendDatagramTo(action: SessionAction.SendDatagramTo) {
        val resource = synchronized(lock) { resources[action.id] } as? Resource.Udp ?: return
        val address = ipv4ToInt(action.host)
        if (address == null) {
            options.log("UDP 发送的目标地址不是 IPv4：${action.host}")
            return
        }
        stack.sendUdp(address, action.port, resource.port, action.bytes)
        for (packet in stack.takeOutboundPackets()) sendIpPacket(packet)
    }

    private fun closeResource(id: Int) {
        val resource = synchronized(lock) { resources.remove(id) } ?: return
        when (resource) {
            is Resource.Listen -> stack.stopListening(resource.port)
            is Resource.Tcp -> stack.closeTcp(resource.tuple, now())
            is Resource.Udp -> Unit
        }
        synchronized(lock) { pendingConnects.remove(id) }
        remoteUdpTargets.remove(id)
    }

    // ------------------------------------------------------------------ 工具

    private fun findListenByPort(port: Int): Resource.Listen? = synchronized(lock) {
        resources.values.filterIsInstance<Resource.Listen>().firstOrNull { listen -> listen.port == port }
    }

    private fun findTcpId(tuple: TcpTuple): Int? = synchronized(lock) {
        resources.values.filterIsInstance<Resource.Tcp>().firstOrNull { tcp -> tcp.tuple == tuple }?.id
    }

    /** 把 "192.168.66.1" 转成 Int（网络序）。格式不对返回 null。 */
    private fun ipv4ToInt(host: String): Int? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        var value = 0
        for (part in parts) {
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            value = (value shl 8) or octet
        }
        return value
    }

    private fun now(): Long = System.nanoTime() / 1_000_000

    private fun describe(t: Throwable): String = "${t.javaClass.simpleName}: ${t.message}"

    companion object {
        /** 发一块 NTB 的超时（毫秒）。 */
        private const val SEND_TIMEOUT_MILLIS = 1_000

        /** 失败的整块写在发送线程上重试前稍作退避，保持队首而不忙等。 */
        private const val SEND_RETRY_BACKOFF_MILLIS = 20L

        /** 结束标记：一个长度为 0 的"帧"。 */
        private val STOP_MARKER = ByteArray(0)
    }
}
