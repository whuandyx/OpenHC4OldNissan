package io.github.gcbond.openhc.connection

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.AppIntents
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.audio.AudioOutput
import io.github.gcbond.openhc.audio.MicInput
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.core.common.identity.IdentityAssets
import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.core.nearby.NearbySession
import io.github.gcbond.openhc.core.auth.AuthMode
import io.github.gcbond.openhc.core.auth.ServiceId
import io.github.gcbond.openhc.core.session.EndReason
import io.github.gcbond.openhc.core.session.ReceiverConfig
import io.github.gcbond.openhc.core.session.ReceiverSession
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SessionLayer
import io.github.gcbond.openhc.core.session.SessionOutput
import io.github.gcbond.openhc.core.session.SocketRunner
import io.github.gcbond.openhc.core.session.VideoParameters
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.platform.compat.DiagLog
import io.github.gcbond.openhc.relay.RelayServer
import io.github.gcbond.openhc.relay.RemoteAudioSink
import io.github.gcbond.openhc.relay.RemoteVideoSink
import io.github.gcbond.openhc.settings.RelayPreferences
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import io.github.gcbond.openhc.platform.usb.UsbStage
import io.github.gcbond.openhc.platform.usb.WiredEndReason
import io.github.gcbond.openhc.connection.stack.UsbSocketRunner
import io.github.gcbond.openhc.platform.net.NtbPort
import io.github.gcbond.openhc.platform.usb.WiredNetwork
import io.github.gcbond.openhc.platform.usb.WiredSession
import io.github.gcbond.openhc.platform.usb.WiredSessionConfig
import io.github.gcbond.openhc.platform.usb.WiredState
import io.github.gcbond.openhc.platform.usb.WiredTimeouts
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.RecoveryPreferences
import io.github.gcbond.openhc.settings.VideoPreferences
import io.github.gcbond.openhc.settings.WiredNetworkPreferences
import io.github.gcbond.openhc.settings.WiredRoute
import io.github.gcbond.openhc.settings.WiredRoutePolicy
import io.github.gcbond.openhc.trust.FileTrustStore
import io.github.gcbond.openhc.trust.TrustStoreCorruptException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 有线投屏的总调度：一次连接从开始到收尾、拔线重插的闸门、界面状态。进程内唯一（应用对象持有），
 * 有连接要求期间由前台服务 [ConnectionService] 保活，切到后台也不断。
 *
 * 一次连接里各零件的接线顺序：
 * 1. 读身份资产、查 VPN 授权、打开信任库、定蓝牙地址和画布、选控制端口，建 [ReceiverConfig]（声明接受触摸）；
 * 2. 起前台服务；用 [SocketRunner] 跑 [ReceiverSession]：控制监听绑通配地址，只接受连到车机 IP 的连接；
 * 3. 收到 ControlListening(端口) 后，用 nearby 按这个端口和配置里同一个蓝牙地址生成 carInfo，开 [WiredSession] 等手机
 *    （监听事先绑在通配地址上，网卡就绪时不用再绑）；
 * 4. 收到 VideoNegotiated 时在协议线程上建 [VideoDecoder]；后续视频回调在协议线程或独立视频解包线程送入解码器队列；
 * 5. 会话事件、有线状态映射成 [ConnectionSignal]，归并成 [state] 给界面。
 *
 * 收尾（不管哪头先结束，都要带走另一头）：执行器 close（趁链路还在发 TEARDOWN、关全部连接）→ 解码器 close →
 * 稍等让最后几个包经 USB 发出 → 有线会话 stop → 等到它报 Ended 才算结束，之后才能开下一次
 * （同一进程同时只能有一个有线会话）。界面显示最先结束的那一头的原因。
 *
 * 发过 carInfo 的连接结束后不立刻重开：手机约 1.5 秒后才退回普通状态，这时发 carInfo 它不理。
 * 要用户拔线等 5 秒再插，手机离开够久后自动开始下一次（[ReplugGate]）。
 *
 * 线程：除 [sendInput]（主线程，直接投到协议线程）外，调度都在自己的 [HandlerThread] 上串行执行；
 * 公开方法可以在任意线程调用。
 */
class ConnectionController(context: Context) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context
    private val settings = AppSettings(app)
    private val recoveryPreferences = RecoveryPreferences(app)
    private val handler by lazy { Handler(HandlerThread("OpenHC-Connection").also { it.start() }.looper) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val usbManager by lazy { app.getSystemService(Context.USB_SERVICE) as? UsbManager }
    /** 信任库目录：不参与备份的应用私有目录。第一次取会建目录，所以留到调度线程上用到时再取。 */
    private val trustDir by lazy { io.github.gcbond.openhc.compat.Compat.noBackupDir(app, TRUST_DIR) }

    private val mutableState = MutableStateFlow(ConnectionUiState())

    /** 界面看的连接状态。 */
    val state: StateFlow<ConnectionUiState> = mutableState.asStateFlow()

    private val mutableRecoveryState = MutableStateFlow(
        RecoveryUiState(
            enabled = recoveryPreferences.enabled,
            maxRetries = recoveryPreferences.maxRetries,
        ),
    )

    /** 有线有限自动恢复状态；不引入新的连接 [Phase]，界面/性能统计可独立读取。 */
    val recoveryState: StateFlow<RecoveryUiState> = mutableRecoveryState.asStateFlow()

    /** [recoveryState] 的简短别名，供轮询型宿主使用。 */
    val recovery: StateFlow<RecoveryUiState> get() = recoveryState

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（发送端报告状态对不上、或回控刚就绪时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：用户要求连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        internal set

    private val hostListeners = CopyOnWriteArrayList<HostListener>()

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    /** 用户要求连接（从开始到停止，含等拔线重插）。 */
    private var connectionWanted = false

    /** 用户在手机插着时点了「停止」：界面回到前台时不再自动开始（见 [startIfPlugged]）。只在调度线程上读写。 */
    private var stoppedWhilePlugged = false
    private var attempt: Attempt? = null
    private var attemptCounter = 0
    private val gate = ReplugGate(REPLUG_ABSENT_MS)
    private var gatePolling = false

    /** 当前用户连接请求已经消耗的自动恢复次数，只在调度线程访问。 */
    private var recoveryRetriesUsed = 0

    /** 设置刷新主动取消待恢复后，必须由明确的手动开始操作解除；不受 USB 重枚举影响。 */
    private var recoveryManualStartRequired = false

    /** 取消旧恢复任务并使其回调失效；每次手动操作/新计划都递增。 */
    private var recoveryGeneration = 0L
    private var recoveryRunnable: Runnable? = null
    private var stableProjectionGeneration = 0L
    private var stableProjectionRunnable: Runnable? = null

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /** 首页「开始」。 */
    fun start() = post {
        recoveryManualStartRequired = false
        // 待恢复期间 connectionWanted 仍为 true；明确按钮要接管这次请求，先释放旧意图，
        // 否则 reset 后再走 StartPolicy 会被当成「已经在连接」而忽略，留下没有任务的等待状态。
        if (attempt == null && mutableRecoveryState.value.status in setOf(RecoveryStatus.WAITING, RecoveryStatus.RETRYING, RecoveryStatus.EXHAUSTED)) {
            connectionWanted = false
        }
        // 用户明确开始代表新一轮连接意图：清掉旧恢复预算和任何待执行的延迟任务。
        resetRecoveryBudget()
        stoppedWhilePlugged = false
        onStartRequest(StartTrigger.BUTTON)
    }

    /**
     * 设置页切换有限恢复后调用。关闭开关或把上限调到已用次数以下会取消待恢复任务，但不重置
     * 已用预算、不主动创建新连接；下一次明确 [start] 才会开始新一轮。
     */
    fun refreshRecoveryPreferences() = post {
        val current = mutableRecoveryState.value
        val enabled = recoveryPreferences.enabled
        val maxRetries = recoveryPreferences.maxRetries
        val mustCancel = current.status == RecoveryStatus.WAITING &&
            (!enabled || recoveryRetriesUsed > maxRetries)
        if (mustCancel) {
            cancelRecovery(resetBudget = false)
            recoveryManualStartRequired = true
            // 取消的是一项由旧连接请求持有的等待；不留 connectionWanted=true，避免下一次手动
            // start 被 StartPolicy 当成「已经在连接」而忽略，也不让前台服务无意义地保活。
            connectionWanted = false
            stoppedWhilePlugged = phonePresent()
            releaseForeground()
        }
        val status = WiredRecoveryPolicy.refreshedStatus(
            current = current.status,
            retriesUsed = recoveryRetriesUsed,
            maxRetries = maxRetries,
            enabled = enabled,
        )
        if (!enabled && attempt == null && current.status != RecoveryStatus.IDLE) {
            // 关闭开关后回前台/重复枚举仍不能把刚取消的连接请求悄悄重开。
            stoppedWhilePlugged = phonePresent()
        }
        publishRecovery(
            status,
            cause = current.lastCause,
            nextRetryAtElapsedMs = if (status == RecoveryStatus.WAITING) current.nextRetryAtElapsedMs else null,
            nextDelayMs = if (status == RecoveryStatus.WAITING) current.nextDelayMs else 0L,
        )
    }

    /** 应用被「设备接入」拉起（插线）。手机重新枚举也会走到这里，按 [StartPolicy] 忽略。 */
    fun onUsbAttached() = post {
        // 闸门关着时的「接入」多半是手机切换模式的重新枚举（例如用户点了停止之后手机退回普通状态），不算重新插线。
        if (gateOpen()) stoppedWhilePlugged = false
        onStartRequest(StartTrigger.USB_ATTACH)
    }

    /**
     * 这次「设备接入」算不算真的插上了手机：没在连接，闸门开着（这次插入没用过，或手机拔下够久）。手机切换模式时的
     * 重新枚举闸门关着，不算。结果在主线程回调。
     */
    fun checkPlug(result: (Boolean) -> Unit) = post {
        val real = attempt == null && !connectionWanted &&
            mutableRecoveryState.value.status != RecoveryStatus.EXHAUSTED && !recoveryManualStartRequired && gateOpen()
        mainHandler.post { result(real) }
    }

    /**
     * 界面回到前台时：手机插着、没在连接、闸门开着、用户也没在这次插入上点过「停止」，就在主线程上调 [start]（当作刚插上）。
     */
    fun startIfPlugged(start: () -> Unit) = post {
        if (!phonePresent()) {
            stoppedWhilePlugged = false
            return@post
        }
        // 自动恢复等待/耗尽时，回前台或重复 USB 枚举不能把待定预算清掉；只让明确的「开始」按钮重置。
        val recoveryWaiting = mutableRecoveryState.value.status == RecoveryStatus.WAITING ||
            mutableRecoveryState.value.status == RecoveryStatus.RETRYING
        val recoveryExhausted = mutableRecoveryState.value.status == RecoveryStatus.EXHAUSTED
        if (attempt == null && !connectionWanted && !stoppedWhilePlugged && !recoveryWaiting &&
            !recoveryExhausted && !recoveryManualStartRequired && gateOpen()) {
            DiagLog.i(TAG, "界面回到前台时手机插着：当作刚插上")
            mainHandler.post(start)
        }
    }

    /** 车机上插着华为 / 荣耀手机（首页据此给出「连接插着的手机」）。任意线程可调。 */
    fun phonePlugged(): Boolean = phonePresent()

    /**
     * 界面回到前台：正在等 USB 授权的话补一次。
     *
     * 车机上插线常被别的应用抢到前台，用户去关掉它时系统的授权框会被当成「取消」，或者用户压根没点。
     * 这里让平台层立刻复查授权、没给就重新弹框，用户不用自己发现「卡住了」再去拔线。
     */
    fun onUiForeground() = post {
        attempt?.wired?.onUiForeground()
    }

    /** 等拔线重插时，用户坚持马上再试（例如手机其实已经换过）。 */
    fun retryNow() = post {
        if (attempt != null) return@post
        recoveryManualStartRequired = false
        resetRecoveryBudget()
        gate.disarm()
        connectionWanted = true
        beginAttempt()
    }

    /** 首页「停止」：本次连接按顺序收尾，不再自动重连。 */
    fun stop() = post {
        connectionWanted = false
        cancelRecovery(resetBudget = true)
        // 手机还插着时用户点了停止：这次插入不再自动开始，拔下重插（或点开始）再说。
        stoppedWhilePlugged = phonePresent()
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return@post
        }
        DiagLog.i(TAG, "用户停止第 ${current.id} 次连接")
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面那边就开始不了（例如用户没同意 VPN 授权）。 */
    fun reportBlocked(notice: Notice) = post {
        if (attempt == null) block(notice)
    }

    /** 用户确认清除损坏的配对记录：把文件改名留存，然后重新开始。 */
    fun resetTrustStoreAndStart() = post {
        if (attempt != null) return@post
        recoveryManualStartRequired = false
        resetRecoveryBudget()
        try {
            FileTrustStore.setAside(trustDir, System.currentTimeMillis())?.let {
                DiagLog.w(TAG, "损坏的配对记录已改名留存为 ${it.name}，之后手机要重新配对")
            }
        } catch (e: IOException) {
            block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
            return@post
        }
        gate.disarm()
        connectionWanted = true
        beginAttempt()
    }

    /**
     * 投屏视图换算好的触摸（主线程）。回控就绪前不发；发送在协议线程上做，异常就地接住：
     * 任务里抛出的异常会让整个执行器退出。
     */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        current.post {
            try {
                current.session.sendInput(input)
            } catch (e: IllegalStateException) {
                // 两边的按下状态对不上（例如回控就绪前的按下没发出去）：清本地状态，下一次按下重新开始。
                DiagLog.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                mutableTouchResets.update { it + 1 }
                emptyList()
            } catch (e: IllegalArgumentException) {
                DiagLog.w(TAG, "触摸不合法，丢弃：${e.message}")
                emptyList()
            }
        }
    }

    fun addHostListener(listener: HostListener) {
        hostListeners += listener
    }

    fun removeHostListener(listener: HostListener) {
        hostListeners -= listener
    }

    /** 前台服务起不来（例如安卓 14 起前台服务的前置条件不满足）。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        connectionWanted = false
        val current = attempt
        if (current == null) {
            block(Notice.StartFailed(message))
        } else {
            current.causes.onFailure(message)
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接。 */
    fun onServiceDestroyed() = post {
        if (!wantsForeground) return@post
        DiagLog.w(TAG, "前台服务被系统结束，停止连接")
        wantsForeground = false
        connectionWanted = false
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current != null) {
            current.causes.onUserStop()
            teardown(current)
        }
    }

    // ---------------------------------------------------------------- 开始

    private fun onStartRequest(trigger: StartTrigger) {
        if (WiredRecoveryPolicy.blocksAfterRecoveryCancel(recoveryManualStartRequired, trigger)) {
            DiagLog.i(TAG, "自动恢复已取消，忽略开始请求（$trigger）；请手动点击开始")
            return
        }
        if (WiredRecoveryPolicy.blocksAutomaticTrigger(mutableRecoveryState.value.status, trigger)) {
            DiagLog.i(TAG, "恢复次数已耗尽，忽略自动开始请求（$trigger）；请手动点击开始")
            return
        }
        val decision = StartPolicy.decide(trigger, connectionWanted || attempt != null, gateOpen())
        DiagLog.i(TAG, "开始请求（$trigger）：$decision")
        when (decision) {
            StartDecision.IGNORE -> Unit
            StartDecision.START -> {
                gate.disarm()
                connectionWanted = true
                beginAttempt()
            }
            StartDecision.WAIT_FOR_REPLUG -> {
                connectionWanted = true
                if (!requestForeground()) {
                    block(Notice.StartFailed(FOREGROUND_FAILED))
                    return
                }
                apply(ConnectionSignal.ReplugWaiting(unplugged = gate.phoneAway))
                ensureGatePolling()
            }
        }
    }

    private fun beginAttempt() {
        if (attempt != null) return
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return block(Notice.IdentityMissing)
            is IdentityLoader.Result.Invalid -> return block(Notice.IdentityInvalid(loaded.reason))
        }
        // 有线走哪条路由设置决定（自动 / 总是 TUN / 总是用户态协议栈，见 WiredRoutePolicy）。
        // VPN 授权不是前提：自动模式下没授权就降级到用户态协议栈。这里只记一笔，方便对着诊断日志看这次走的是哪条路。
        val vpnGranted = VpnConsent.isGranted(app)
        val wiredRoute = WiredRoutePolicy.decide(WiredNetworkPreferences(app).mode, vpnGranted)
        DiagLog.i(TAG, "VPN 授权：${if (vpnGranted) "有" else "无"}；有线方式：${wiredRoute.reason}")
        val trustStore = try {
            FileTrustStore.open(trustDir)
        } catch (e: TrustStoreCorruptException) {
            return block(Notice.TrustStoreCorrupt(e.message ?: ""))
        } catch (e: IOException) {
            return block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
        }
        val bluetooth = BluetoothAddressPolicy.choose(DeviceInfo.systemBluetoothAddress(app), settings.manualBluetoothAddress)
        val fullScreen = settings.fullScreen
        val videoPrefs = VideoPreferences(app)
        val screen = DisplayArea.screenFor(app, fullScreen)
        val resolution = ResolutionChoice.Scaled(settings.resolutionScalePercent)
        val decoderMaxFps = DisplayPlan.decoderMaxFps(screen, videoPrefs.softwareDecode, resolution)
        val display = try {
            DisplayPlan.resolve(
                screen,
                resolution,
                settings.fps,
                settings.uiScalePercent,
                softwareDecode = videoPrefs.softwareDecode,
                decoderMaxFps = decoderMaxFps,
            )
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("屏幕参数不对：${e.message}"))
        }
        DisplayArea.activeFullScreen = fullScreen
        val clarity = ClarityPreferences(app).clarity
        // 上次发出去的 carInfo 还没收尾（进程被杀过）：必须复用那个端口，手机是拿它来连的，换端口连不上。
        val resumePort = settings.pendingControlPort
        DiagLog.i(TAG, "控制端口策略：${settings.pendingControlDiagnostic()}；开机已过 ${android.os.SystemClock.elapsedRealtime()}ms")
        val port = if (resumePort > 0) {
            DiagLog.i(TAG, "接管上次没完成的连接：复用控制端口 $resumePort（手机可能已经切成 USB 网卡）")
            resumePort
        } else {
            try {
                pickControlPort()
            } catch (e: IOException) {
                return block(Notice.StartFailed("找不到能用的端口：${e.message}"))
            }
        }
        val audio = AudioPreferences(app).toSettings()
        val micGranted = MicPermission.granted(app)
        val mic = AudioPreferences(app).micSettings(micGranted)
        val config = try {
            ReceiverConfig(
                identity = identity,
                bluetoothAddress = bluetooth.address,
                localIp = CAR_IP,
                controlPort = port,
                display = display.withClarity(clarity),
                authEnvelopeVersion = identity.authEnvelopeVersion,
                trustStore = trustStore,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).enabled,
                audio = audio,
                mic = mic,
            )
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("配置不合法：${e.message}"))
        }
        if (!requestForeground()) return block(Notice.StartFailed(FOREGROUND_FAILED))

        val grace = UsbAutoConnectPolicy.permissionGraceMs(UsbAutoConnect.isEnabled(app), settings.usbAttachAccepted)
        val storedIdentity = trustStore.findLocalIdentity(
            ServiceId.of(identity.authService), config.deviceId.toByteArray(Charsets.US_ASCII),
        ) != null
        DiagLog.i(TAG, "认证身份检查：localIdentityStored=$storedIdentity；已配对手机=${trustStore.peerCount}；身份长度=${config.deviceId.length}")
        val current = Attempt(++attemptCounter, identity, config, grace, resumePort)
        attempt = current
        io.github.gcbond.openhc.settings.DiagnosticLog.beginSession("wired-attempt", mapOf(
            "resolution" to "${display.width}x${display.height}", "fps" to display.fps.toString(),
        ))
        inputTarget = current
        DiagLog.i(
            TAG,
            "第 ${current.id} 次连接：蓝牙地址来源 ${bluetooth.source}，deviceId ${config.deviceId.take(4)}…，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}（界面大小 ${settings.uiScalePercent}%）GOP ${display.gop}" +
                "，解码 ${if (videoPrefs.softwareDecode) "软件" else "硬件优先"}" +
                "（解码器上限 ${decoderMaxFps.let { if (it > 0) "$it 帧" else "查不到" }}）" +
                "（全屏${if (DisplayArea.activeFullScreen) "开" else "关，让出底部导航栏 ${DisplayArea.navigationBarHeight(app)} 像素"}），控制端口 $port，" +
                "已配对手机 ${trustStore.peerCount} 台，USB 授权宽限 ${grace}ms",
        )
        DiagLog.i(TAG, "第 ${current.id} 次连接的清晰度：${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}")
        DiagLog.i(TAG, "第 ${current.id} 次连接的声音设置：${audio ?: "关（不声明扬声器）"}")
        DiagLog.i(
            TAG,
            "第 ${current.id} 次连接的车机麦克风：" +
                (mic?.toString() ?: if (micGranted) "关（设置里关了，不声明麦克风）" else "不声明（没有录音权限）"),
        )
        // 用户态协议栈模式下 runner 不能启：它会把 session 启动掉（一个 session 只能 start 一次），
        // 而且它监听的端口在内核里，手机经 USB 网卡发来的连接到不了那儿。
        // 那条路要等手机切成 USB 网卡、WiredSession 把链路交上来才建 UsbSocketRunner。
        // 必须用 startWired 里同一个判定结果（设置说了算），不能只看 VPN 授权：
        // 设置选「用户态协议栈」但授权还在时，!vpnGranted 是 false，会先启内核 runner，
        // 接着 startWired 又建 UsbSocketRunner 调 session.start，撞「start 只能调用一次」直接死。
        current.route = wiredRoute
        current.userStackMode = wiredRoute.userStack
        apply(ConnectionSignal.AttemptStarted(current.id))
        if (current.userStackMode) {
            // 用户态协议栈模式下没有内核监听，等不来 ControlListening 事件，必须自己先把有线流程推起来：
            // 发 carInfo 让手机切成 USB 网卡 → 链路交上来 → 才建 UsbSocketRunner（它会调用 session.start，
            // 那个 Listen 动作由它自己在用户态栈上开，端口就是 carInfo 里这个）。
            startWired(current, port)
        } else {
            current.runner.start()
        }
        current.relayServer?.start()
        watchTermination(current)
    }

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: Notice) {
        DiagLog.w(TAG, "不能开始：$notice")
        connectionWanted = false
        cancelRecovery(resetBudget = false)
        apply(ConnectionSignal.Blocked(notice))
        releaseForeground()
    }

    // ---------------------------------------------------------------- 一次连接

    /** 一次连接持有的全部资源。 */
    private inner class Attempt(
        val id: Int,
        val identity: IdentityAssets,
        val config: ReceiverConfig,
        val permissionGraceMs: Long,
        /** 接管上一次没完成的连接时要复用的控制端口；0 表示正常从头开始。 */
        val resumePort: Int = 0,
    ) {
        /** 是否“中转手机”模式：本机不解码/不放音，音视频经 TCP 转发给车机瘦客户端。 */
        val relayEnabled = RelayPreferences(app).isRelay

        /** 中转服务端：车机瘦客户端连进来，收输入、发音视频；非中转模式为 null。 */
        val relayServer: RelayServer? = if (relayEnabled) {
            RelayServer(
                RelayPreferences(app).port,
                onInput = { input -> sendInput(input) },
                onControl = { cmd ->
                    if (cmd == io.github.gcbond.openhc.relay.RelayProtocol.CTRL_STOP) this@ConnectionController.stop()
                },
                log = { msg -> DiagLog.i(TAG, "[relay] $msg") },
            )
        } else null
        private val remoteVideoSink = relayServer?.let { s -> RemoteVideoSink { bytes, ptsUs -> s.sendVideo(bytes, ptsUs) } }
        private val remoteAudioSink = relayServer?.let { s -> RemoteAudioSink { p -> s.sendAudio(p) } }

        val sink = ForwardingSink().also { if (relayEnabled) it.target = remoteVideoSink }

        @Volatile var authMode: AuthMode? = null

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上发给手机。 */
        val keys = MediaKeys.Target("有线 #$id", voice = {
            if (!tearingDown) post { if (tearingDown) emptyList() else MediaKeys.voiceNow(session::sendVoiceButton) }
        }) { key ->
            if (!tearingDown) post { MediaKeys.sendNow("有线 #$id", key, session::sendInput) }
        }

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。车机这边的焦点变化（别的应用抢走焦点等）
         * 投到协议线程上发给手机；媒体焦点拿着与否报给 [MediaKeys]（媒体按钮会话跟着它建和关）。
         * 中转模式下不放声音（audio=null），改由 [remoteAudioSink] 转发给车机。
         */
        val audio: AudioOutput? = if (relayEnabled) null else {
            AudioOutput(app, id, mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) }) { change ->
                post { session.sendAudioFocus(change) }
            }
        }

        /** 车机麦克风入口：麦克风回调在协议线程上，采到的声音经执行器投回协议线程送出；收尾时同样在执行器停下之后关。 */
        val mic: MicInput = MicInput(app, id)
        private val audioListener: AudioStreamListener = audio ?: remoteAudioSink ?: AudioStreamListener.NONE
        val session: ReceiverSession = ReceiverSession(config, sink, audioListener, mic)
        /**
         * 有线连接的用户态协议栈执行器。
         *
         * 只有 [WiredSessionConfig.NetworkMode.USER_STACK] 模式才会创建：那时没有 TUN，
         * 由它自己从 USB 网卡读帧、跑 TCP、把数据交给 [session]。
         * 无线连接和 TUN 模式都是 null，走 [runner]。
         */
        @Volatile var usbRunner: UsbSocketRunner? = null
        val usbRunnerLifecycle = UsbRunnerLifecycle<UsbSocketRunner>()

        /**
         * 这次连接的有线部分走用户态协议栈。
         *
         * 这时 [runner] 全程不启动：一个 [session] 只能被 start 一次，两个执行器都启会撞车；
         * 而且 [runner] 用的是内核 socket，手机在 USB 网卡上的流量根本到不了它，启了也没用。
         * 协议线程、收发、定时全由 [usbRunner] 一个人管。
         */
        var userStackMode: Boolean = false

        /** 这次连接定的有线路由（设置 + VPN 授权一起决定）；[userStackMode] 与它同源。 */
        var route: WiredRoute = WiredRoute(userStack = false, reason = "")

        val runner: SocketRunner = SocketRunner(
            session,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(onThreadStart = io.github.gcbond.openhc.connection.SessionThreadPriority::apply, threadName = "OpenHC-Session-$id", log = { DiagLog.i(TAG_SESSION, "[$id] $it") }),
        )

        /**
         * 把任务投到当前真正在跑的那个执行器上。
         *
         * 上层（触摸、媒体键、音频焦点、麦克风）只认这个入口，不关心走的是 TUN 还是用户态协议栈。
         * 用户态协议栈模式要等手机切成 USB 网卡、[usbRunner] 建好才开始收任务；在那之前丢掉即可
         * （那时会话还没连上手机，输入本来也没意义）。
         */
        fun post(task: (Long) -> List<SessionOutput>) {
            if (!userStackMode) {
                runner.submit(task)
                return
            }
            (usbRunner ?: return).submit(task)
        }

        init {
            mic.attach { bytes, done ->
                post { now ->
                    done()
                    session.sendMicAudio(bytes, 0, bytes.size, now)
                }
            }
        }
        val causes = EndCauseTracker()
        var wired: WiredSession? = null
        var wiredEnded = false
        /** 有线会话在超时回调中被放弃标记；此时不能把旧资源当成已完全收尾来自动恢复。 */
        var cleanupTimedOut = false
        /** 执行器 close() 强行关闭后仍未确认退出，或有线收尾超时；本 attempt 禁止自动恢复。 */
        var cleanupAbandoned = false
        var replugRequired = false
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        var finished = false

        /** 有线会话在等手机切成 USB 网卡（已发 carInfo）。 */
        var waitingForSwitch = false
        var switchWatchRunning = false
        val switchAbsence = AbsenceTimer()

        /** 等切换时手机已经连续拔下够久：拔线重插的要求已经满足，下一次不用再等。 */
        var replugSatisfied = false

        /** 协议线程建、调度线程收尾时关。 */
        @Volatile
        var videoDecoder: VideoDecoder? = null

        /**
         * 保护 [videoDecoder]：协议线程建、调度线程收尾时关，两边都在这把锁里改。收尾在关执行器之前就置了 tearingDown，
         * 但执行器关闭超时、被强行放弃时协议线程可能还在建解码器；靠这把锁保证建了的一定被收尾关掉，收尾之后不再建。
         */
        val decoderLock = Any()

        /** 解码器选项（上屏节拍开关），开始连接时在调度线程上读一次设置。 */
        val videoOptions: VideoDecoder.Options = VideoPreferences(app).decoderOptions()

        @Volatile
        var inputReady = false

        /** 收到第一帧后视为一次成功投屏，用来重置本轮有限恢复预算。 */
        var diagnosticEnded = false
        var projectionSucceeded = false
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: AccessUnitSink? = null

        override fun onAccessUnit(unit: AccessUnit) {
            target?.onAccessUnit(unit)
        }
    }

    /** 会话事件，在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        // 认证消息码数量很少，落盘才能通过 U 盘日志定位失败阶段；不记录消息正文或密钥。
        if (event is SessionEvent.Diagnostic && event.layer != SessionLayer.AUTH) {
            DiagLog.d(TAG_SESSION, "[${current.id}] $event")
        } else {
            DiagLog.i(TAG_SESSION, "[${current.id}] $event")
        }
        when (event) {
            is SessionEvent.AuthStarted -> current.authMode = event.mode
            // 在协议线程上同步建好解码器，再接收视频任务，保证第一帧到时解码器已经接上。
            is SessionEvent.VideoNegotiated -> prepareDecoder(current, event.video)
            // 结束原因按发生的先后记，不等调度线程排到。
            is SessionEvent.Ended -> current.causes.onSessionEnded(event.reason)
            // 回车机桌面（点「车机」图标）：在协议线程上直接投给界面层，不等调度线程。
            is SessionEvent.DeviceSessionReady -> CarHome.onDeviceSessionReady()
            // 点「车机」图标：中转模式让接收端回桌面（本机保持中转），本机直接投屏时才自己回桌面。
            SessionEvent.ProjectionPaused -> if (current.relayEnabled) {
                CarHome.onProjectionPaused("有线 #${current.id}") {
                    // 双通道：即时帧 + 每秒轮询的序号（连接关闭时帧可能丢，序号由接收端轮询兜底）。
                    io.github.gcbond.openhc.relay.RelayHomeSignal.bump()
                    current.relayServer?.sendControl(io.github.gcbond.openhc.relay.RelayProtocol.CMD_REMOTE_HOME)
                }
            } else {
                CarHome.onProjectionPaused("有线 #${current.id}")
            }
            else -> Unit
        }
        post { onSessionEvent(current, event) }
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        // 中转模式：本机不解码，视频帧已在 [ForwardingSink] 旁路给车机，这里什么都不建。
        if (current.relayEnabled) return
        val decoder = synchronized(current.decoderLock) {
            if (current.tearingDown) return
            current.videoDecoder ?: VideoDecoder(DecoderListener(current.id), current.videoOptions).also {
                current.videoDecoder = it
                current.sink.target = it
                mutableDecoder.value = it
            }
        }
        // 有视频流了：让音频改用薄缓冲。视频解码到上屏只要 13ms，音频厚缓冲却要 1000ms，
        // 差一秒就是音画不同步（实测安卓 9 车机播视频时很明显）。
        current.audio?.onVideoActive(true)
        decoder.prepare(video.width, video.height, video.fps)
    }

    private inner class DecoderListener(private val attemptId: Int) : VideoDecoder.Listener {
        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.VideoSize(width, height)) }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(ConnectionSignal.DecoderProblem(detail)) }
        }
    }

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        apply(ConnectionSignal.Session(event))
        when (event) {
            is SessionEvent.ControlListening -> startWired(current, event.port)
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.config.mediaKeyInput, event.video.keyInput)
            }
            // 第一帧已经真正投屏：之前失败 attempt 消耗的恢复预算不应形成长期失败环。
            is SessionEvent.VideoStarted -> {
                if (!current.projectionSucceeded) {
                    current.projectionSucceeded = true
                    io.github.gcbond.openhc.settings.DiagnosticLog.projecting()
                    scheduleStableProjectionReset(current)
                }
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            is SessionEvent.Ended -> {
                endDiagnosticSession(current, event.reason.toString(), !current.tearingDown && event.reason != EndReason.LocalStop)
                if (current.tearingDown) maybeFinish(current) else teardown(current)
            }
            else -> Unit
        }
    }

    private fun startWired(current: Attempt, port: Int) {
        if (current.tearingDown || current.wired != null) return
        val carInfo = try {
            // 端口取监听实际开在的端口；蓝牙地址必须和会话配置里的是同一个，几处的 deviceId 才同源。
            NearbySession.carInfo(current.identity.host, current.config.bluetoothAddress, CAR_IP, port)
        } catch (e: IllegalArgumentException) {
            current.causes.onFailure("生成 carInfo 失败：${e.message}")
            teardown(current)
            return
        }
        // 走哪条路由在 beginAttempt 里就定了（设置 + 当时的 VPN 授权一起决定），这里复用同一个结果：
        // 重新算一次会在中途授权状态变化时和 userStackMode 分叉，出现「两个执行器都启」的撞车。
        val route = current.route
        val wiredConfig = WiredSessionConfig(
            carInfo = carInfo,
            carAddress = CAR_ADDRESS,
            networkMode = if (route.userStack) {
                WiredSessionConfig.NetworkMode.USER_STACK
            } else {
                WiredSessionConfig.NetworkMode.VPN_TUN
            },
            timeouts = WiredTimeouts(permissionGraceMs = current.permissionGraceMs),
            vpnSessionName = VPN_SESSION_NAME,
            vpnConfigureIntent = AppIntents.openApp(app),
            resumePort = current.resumePort,
            rootUsbFallback = io.github.gcbond.openhc.BuildConfig.ROOT_USB_FALLBACK && Build.VERSION.SDK_INT in 16..20,
        )
        DiagLog.i(TAG, "有线方式：${route.reason}")
        if (route.userStack) {
            DiagLog.i(TAG, "走用户态协议栈（不建 TUN，不需要特权）")
        }
        // 先记下端口再发 carInfo：万一本进程在手机切成网卡之后被杀，下次启动靠它接管（见 Attempt.resumePort）。
        settings.pendingControlPort = port
        val wired = WiredSession(app, wiredConfig, object : WiredSession.Callback {
            override fun onStateChanged(state: WiredState) {
                post { onWiredState(current, state) }
            }

            // 用户态协议栈模式：网卡就绪时把链路接给 UsbSocketRunner，由它自己收发帧。
            override fun onUsbLinkReady(network: WiredNetwork, link: NtbPort) {
                val started = current.usbRunnerLifecycle.start(
                    eligible = { current === attempt && !current.tearingDown && !current.finished },
                    create = {
                        UsbSocketRunner(
                            current.session,
                            { event -> onProtocolEvent(current, event) },
                            link,
                            CAR_ADDRESS.address,
                            UsbSocketRunner.Options(
                                threadName = "OpenHC-UsbStack-${current.id}",
                                log = { DiagLog.i(TAG_SESSION, "[${current.id}] 用户态栈: $it") },
                            ),
                        )
                    },
                    launch = { usbRunner ->
                        current.usbRunner = usbRunner
                        usbRunner.start()
                    },
                )
                if (started) DiagLog.i(TAG, "用户态协议栈已启动，开始处理手机连接")
                else DiagLog.i(TAG, "忽略旧会话、收尾中或重复的 USB 就绪回调")
            }
        })
        current.wired = wired
        DiagLog.i(TAG, "控制监听已就绪（端口 $port），carInfo ${carInfo.size} 字节已生成，开始等手机")
        wired.start()
    }

    /** 主调度线程上只结束一次，避免稍后到达的 STOPPED 覆盖最初故障原因。 */
    private fun endDiagnosticSession(current: Attempt, reason: String, abnormal: Boolean) {
        if (current.diagnosticEnded) return
        current.diagnosticEnded = true
        io.github.gcbond.openhc.settings.DiagnosticLog.endSession(reason, abnormal)
    }

    private fun onWiredState(current: Attempt, state: WiredState) {
        if (current !== attempt || current.finished) return
        state.toProgress()?.let { apply(ConnectionSignal.Wired(it)) }
        current.waitingForSwitch = state is WiredState.WaitingForPhoneSwitch
        if (current.waitingForSwitch) watchUsbAbsenceWhileSwitching(current)
        if (state is WiredState.Ended) {
            current.wiredEnded = true
            current.replugRequired = state.replugRequired
            current.causes.onWiredEnded(state.reason, state.detail)
            endDiagnosticSession(current, state.reason.toString(),
                !current.tearingDown && state.reason !in setOf(WiredEndReason.PHONE_UNPLUGGED, WiredEndReason.STOPPED))
            if (current.tearingDown) maybeFinish(current) else teardown(current)
        }
    }

    /**
     * USB 模式切换和物理拔线都会让普通设备消失，不能仅凭设备缺失 5 秒判定拔线。
     * 这里仅记录缺失/恢复；由平台层的 phoneSwitchMs（默认 90 秒）统一结束未完成的切换。
     * 用户仍可手动停止；实际拔线时也会等待该超时，不自动提前重开连接。
     */
    private fun watchUsbAbsenceWhileSwitching(current: Attempt) {
        if (current.switchWatchRunning) return
        current.switchWatchRunning = true
        current.switchAbsence.reset()
        DiagLog.i(TAG, "USB 切换诊断：设备缺失不按 5 秒拔线处理，继续等待平台切换超时")
        handler.post(object : Runnable {
            private var nextReportMs = REPLUG_ABSENT_MS

            override fun run() {
                if (current.finished || current.tearingDown || !current.waitingForSwitch) {
                    current.switchWatchRunning = false
                    return
                }
                val now = SystemClock.elapsedRealtime()
                current.switchAbsence.update(phonePresent(), now)
                val awayMs = current.switchAbsence.awayFor(now)
                if (awayMs >= nextReportMs) {
                    DiagLog.i(TAG, "USB 切换期间未识别到手机已 ${awayMs / 1000} 秒：继续等待 USB 网卡，不判定物理拔线")
                    nextReportMs = awayMs + 15_000L
                } else if (awayMs == 0L && nextReportMs > REPLUG_ABSENT_MS) {
                    DiagLog.i(TAG, "USB 切换期间重新识别到手机，继续等待 USB 网卡")
                    nextReportMs = REPLUG_ABSENT_MS
                }
                handler.postDelayed(this, GATE_POLL_MS)
            }
        })
    }

    /** 执行器意外退出（不会有 Ended 事件）时也要能收尾：另开一个线程等它结束。 */
    private fun watchTermination(current: Attempt) {
        thread(name = "OpenHC-SessionWatch-${current.id}", isDaemon = true) {
            try {
                // 用户态协议栈模式下 runner 根本没启动，等它永远等不到；要等的是真正在跑的那个。
                while (!awaitRunnerTermination(current, WATCH_SLICE_MS)) {
                    // 一直等到执行器结束。
                }
            } catch (e: InterruptedException) {
                return@thread
            }
            post { onRunnerTerminated(current) }
        }
    }

    /** 等这次连接真正在跑的执行器结束。[current] 里那个是哪个，取决于走的是 TUN 还是用户态协议栈。 */
    private fun awaitRunnerTermination(current: Attempt, sliceMillis: Long): Boolean {
        if (!current.userStackMode) return current.runner.awaitTermination(sliceMillis)
        // usbRunner 是手机切成 USB 网卡之后才建的；在那之前一直等（除非这次连接已经在收尾）。
        val runner = current.usbRunner ?: run {
            if (current.tearingDown || current.finished) return true
            // 网卡切换前没有可 join 的线程，仍须等待一个检查周期，避免监视线程空转占满 CPU。
            Thread.sleep(minOf(sliceMillis, 250L))
            return current.tearingDown || current.finished
        }
        return runner.awaitTermination(sliceMillis)
    }

    private fun onRunnerTerminated(current: Attempt) {
        if (current.finished) return
        // 用户态协议栈模式下真正在跑的是 usbRunner，它的失败才是这次连接的失败。
        val failure = if (current.userStackMode) current.usbRunner?.failure else current.runner.failure
        failure?.let {
            DiagLog.e(TAG, "第 ${current.id} 次连接的执行器意外结束", it)
            current.causes.onFailure("执行器意外结束：${it.javaClass.simpleName}：${it.message}")
            io.github.gcbond.openhc.settings.DiagnosticLog.incident("runner_failed")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 按顺序收尾，见类注释。可重复调用。 */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        val usbRunner = current.usbRunnerLifecycle.stop { current.tearingDown = true }
        // 投屏稳定计时只代表仍在投屏；收尾一开始就取消，不能在资源关闭期间把预算清零。
        if (attempt === current) cancelStableProjectionReset()
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 1. 协议层：链路还在时 TEARDOWN 才发得出去；会话已经结束时立即返回，否则最多阻塞几秒。
        // 用户态协议栈模式下真正在跑协议的是 usbRunner，要关它；runner 从未启动，close 会立即返回。
        usbRunner?.close()
        current.runner.close()
        val executorStillRunning = if (current.userStackMode) {
            current.usbRunner?.isTerminated == false
        } else {
            !current.runner.isTerminated
        }
        if (executorStillRunning) {
            current.cleanupAbandoned = true
            DiagLog.w(TAG, "第 ${current.id} 次连接的执行器强行关闭后仍未退出；本次禁止自动恢复，等待旧资源结束")
        }
        // 声音：执行器已经停了，不会再有音频回调。
        current.audio?.close()
        current.mic.close()
        current.relayServer?.stop()
        // 2. 解码器：执行器已经停了，不会再有帧送进来。
        // 执行器停了就不会再有帧送进来；关闭超时、强行放弃时协议线程可能还在建，见 [Attempt.decoderLock]。
        val decoder = synchronized(current.decoderLock) {
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        decoder?.close()
        // 3. 有线链路：稍等一下，让 TEARDOWN 和关连接的包经 TUN、USB 发到手机，再停。
        val wired = current.wired
        if (wired != null && !current.wiredEnded) {
            handler.postDelayed({ if (!current.wiredEnded) wired.stop() }, LINK_DRAIN_MS)
            handler.postDelayed({
                if (!current.finished && !current.wiredEnded) {
                    current.cleanupTimedOut = true
                    current.cleanupAbandoned = true
                    DiagLog.w(
                        TAG,
                        "有线会话 ${WIRED_STOP_TIMEOUT_MS / 1000} 秒内没有结束，标记旧资源未收尾；" +
                            "本次禁止自动恢复，需人工处理（下次开始可能报「已有有线会话」）",
                    )
                    current.wiredEnded = true
                    maybeFinish(current)
                }
            }, WIRED_STOP_TIMEOUT_MS)
        }
        maybeFinish(current)
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown) return
        if (current.userStackMode) {
            // 用户态协议栈模式下 runner 从未启动（它的 isTerminated 永远是 false），要等的是 usbRunner。
            if (current.usbRunner?.isTerminated == false) return
        } else if (!current.runner.isTerminated) {
            return
        }
        if (current.wired != null && !current.wiredEnded) return
        current.finished = true
        if (attempt === current) {
            cancelStableProjectionReset()
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        // 手机要求免码回连、车机上却没有它的信任记录：拔线重插、重试多少次都过不去（手机不会改发 has_pin=true）。
        // 这种情况不能进「拔线重插」那个阶段——那提示会把人引去拔插线，而真正要做的是在手机上删除这台车机重新配对。
        val authNotTrusted = (cause as? EndCause.Session)?.reason.let {
            it is EndReason.AuthFailed && requiresRePairing(current.authMode, it.failure)
        }
        // 等切换时已经拔下够久：不用再等拔线重插。
        val replugPending = current.replugRequired && !current.replugSatisfied && !authNotTrusted
        // 只有不需要拔线、手机还在、闸门开放且旧 attempt 已彻底收尾时才允许排队恢复。
        // WiredRecoveryPolicy 还会再次检查 replugRequired，避免后续改动绕过 ReplugGate。
        val recoveryPlan = if (!replugPending) {
            WiredRecoveryPolicy.next(
                cause = cause,
                retriesUsed = recoveryRetriesUsed,
                replugRequired = current.replugRequired,
                phonePresent = phonePresent(),
                gateOpen = gateOpen(),
                connectionWanted = connectionWanted,
                config = WiredRecoveryConfig(
                    enabled = recoveryPreferences.enabled,
                    maxRetries = recoveryPreferences.maxRetries,
                ),
                cleanupComplete = !current.cleanupTimedOut && !current.cleanupAbandoned,
            )
        } else {
            null
        }
        val keepForReplug = current.replugRequired && cause !is EndCause.UserStop && !authNotTrusted
        val keepConnecting = connectionWanted && cause !is EndCause.UserStop && !authNotTrusted &&
            (keepForReplug || recoveryPlan != null)
        DiagLog.i(
            TAG,
            "第 ${current.id} 次连接已收尾：${WiredRecoveryPolicy.reasonTag(cause)}；" + when {
                current.cleanupAbandoned || current.cleanupTimedOut -> "旧资源未完全收尾，禁止自动恢复，需人工处理"
                authNotTrusted -> "免码回连的信任记录缺失或证明失败，停止自动重试；请在手机上删除这台车机再重新配对"
                !current.replugRequired -> "没有发过 carInfo"
                replugPending -> "这次插入已经用过，要拔线等 5 秒再插"
                else -> "手机已经拔下够久，可以直接再插"
            },
        )
        // 这次连接彻底结束了：待接管的端口不再有效（手机那边也会自己退回普通状态）。
        settings.pendingControlPort = 0
        if (replugPending) gate.arm(SystemClock.elapsedRealtime(), phonePresent())
        if (!keepConnecting) connectionWanted = false
        apply(ConnectionSignal.AttemptFinished(cause, replugPending, keepConnecting))
        if (!keepConnecting) {
            releaseForeground()
            if (shouldMarkRecoveryExhausted(cause, current.replugRequired, replugPending, authNotTrusted)) {
                publishRecovery(RecoveryStatus.EXHAUSTED, cause = cause)
            } else {
                publishRecovery(RecoveryStatus.IDLE, cause = cause)
            }
        } else if (recoveryPlan != null) {
            scheduleRecovery(recoveryPlan, cause)
        } else if (!replugPending) {
            beginAttempt()
        } else {
            publishRecovery(RecoveryStatus.IDLE, cause = cause)
        }
        ensureGatePolling()
    }

    // ---------------------------------------------------------------- 有线有限自动恢复

    /** 从调度线程读取当前设置并发布，避免 UI 需要碰 SharedPreferences 才能画状态。 */
    private fun publishRecovery(
        status: RecoveryStatus,
        cause: EndCause? = mutableRecoveryState.value.lastCause,
        nextRetryAtElapsedMs: Long? = null,
        nextDelayMs: Long = 0L,
    ) {
        mutableRecoveryState.value = RecoveryUiState(
            status = status,
            enabled = recoveryPreferences.enabled,
            retriesUsed = recoveryRetriesUsed,
            maxRetries = recoveryPreferences.maxRetries,
            nextRetryAtElapsedMs = nextRetryAtElapsedMs,
            nextDelayMs = nextDelayMs,
            lastCause = cause,
        )
        notifyHost()
    }

    /** 取消旧延迟任务并使其 token 失效；仅调度线程调用。 */
    private fun cancelRecovery(resetBudget: Boolean) {
        recoveryGeneration++
        recoveryRunnable?.let(handler::removeCallbacks)
        recoveryRunnable = null
        if (resetBudget) recoveryRetriesUsed = 0
        publishRecovery(
            RecoveryStatus.IDLE,
            cause = if (resetBudget) null else mutableRecoveryState.value.lastCause,
        )
    }

    /** 手动 start 或稳定投屏后的新一轮预算。 */
    private fun resetRecoveryBudget() {
        cancelStableProjectionReset()
        cancelRecovery(resetBudget = true)
    }

    private fun scheduleStableProjectionReset(current: Attempt) {
        cancelStableProjectionReset()
        val generation = ++stableProjectionGeneration
        val reset = Runnable {
            if (generation != stableProjectionGeneration || current !== attempt || current.finished ||
                current.tearingDown || !current.projectionSucceeded
            ) return@Runnable
            stableProjectionRunnable = null
            DiagLog.i(TAG, "投屏已稳定 ${PROJECTION_STABLE_RESET_MS / 1000} 秒，重置自动恢复预算")
            resetRecoveryBudget()
        }
        stableProjectionRunnable = reset
        handler.postDelayed(reset, PROJECTION_STABLE_RESET_MS)
    }

    private fun cancelStableProjectionReset() {
        stableProjectionGeneration++
        stableProjectionRunnable?.let(handler::removeCallbacks)
        stableProjectionRunnable = null
    }

    private fun scheduleRecovery(plan: WiredRecoveryPlan, cause: EndCause) {
        // maybeFinish 已确认旧 attempt、执行器、有线会话都已结束；这里只保留一个带 generation 的任务。
        recoveryRetriesUsed = plan.retryNumber
        val generation = ++recoveryGeneration
        val dueAt = SystemClock.elapsedRealtime() + plan.delayMillis
        DiagLog.i(
            TAG,
            "自动恢复已排队：原因 ${WiredRecoveryPolicy.reasonTag(cause)}；" +
                "第 ${plan.retryNumber}/${recoveryPreferences.maxRetries} 次；延迟 ${plan.delayMillis}ms",
        )
        val retry = Runnable {
            if (generation != recoveryGeneration) return@Runnable
            recoveryRunnable = null
            if (!connectionWanted || attempt != null) {
                publishRecovery(RecoveryStatus.IDLE, cause)
                return@Runnable
            }
            if (!recoveryPreferences.enabled || recoveryRetriesUsed > recoveryPreferences.maxRetries) {
                connectionWanted = false
                val status = if (recoveryPreferences.enabled) RecoveryStatus.EXHAUSTED else RecoveryStatus.IDLE
                publishRecovery(status, cause)
                releaseForeground()
                return@Runnable
            }
            val present = phonePresent()
            val open = gateOpen()
            if (!present) {
                DiagLog.i(TAG, "自动恢复取消：手机当前不在车机上")
                connectionWanted = false
                publishRecovery(RecoveryStatus.IDLE, cause)
                releaseForeground()
                return@Runnable
            }
            if (!open) {
                // 任何闸门关闭都只能显示既有拔线提示，不能靠延迟任务绕过。
                publishRecovery(RecoveryStatus.IDLE, cause)
                apply(ConnectionSignal.ReplugWaiting(unplugged = gate.phoneAway))
                ensureGatePolling()
                return@Runnable
            }
            publishRecovery(RecoveryStatus.RETRYING, cause)
            DiagLog.i(TAG, "自动恢复开始：第 ${plan.retryNumber} 次")
            beginAttempt()
        }
        recoveryRunnable = retry
        publishRecovery(
            RecoveryStatus.WAITING,
            cause = cause,
            nextRetryAtElapsedMs = dueAt,
            nextDelayMs = plan.delayMillis,
        )
        handler.postDelayed(retry, plan.delayMillis)
    }

    private fun shouldMarkRecoveryExhausted(
        cause: EndCause,
        replugRequired: Boolean,
        replugPending: Boolean,
        authNotTrusted: Boolean,
    ): Boolean {
        if (replugRequired || replugPending || authNotTrusted) return false
        if (!recoveryPreferences.enabled || !WiredRecoveryPolicy.isTransient(cause)) return false
        return recoveryRetriesUsed >= recoveryPreferences.maxRetries
    }

    // ---------------------------------------------------------------- 拔线重插

    private fun gateOpen(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (gate.isArmed) gate.onPresence(phonePresent(), now)
        return gate.isOpen(now)
    }

    /** 闸门关着时每半秒查一次手机在不在：用户没在连接时也查，好判断下一次插线是不是拔够了时间。 */
    private fun ensureGatePolling() {
        if (gatePolling || !gate.isArmed) return
        gatePolling = true
        handler.post(gatePoll)
    }

    private val gatePoll = object : Runnable {
        override fun run() {
            gatePolling = false
            if (!gate.isArmed) return
            val now = SystemClock.elapsedRealtime()
            val present = phonePresent()
            gate.onPresence(present, now)
            if (gate.isOpen(now)) {
                gate.disarm()
                DiagLog.i(TAG, "手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上，可以重新连接")
                if (connectionWanted && attempt == null) beginAttempt()
                return
            }
            if (connectionWanted && attempt == null) apply(ConnectionSignal.ReplugWaiting(unplugged = !present))
            gatePolling = true
            handler.postDelayed(this, GATE_POLL_MS)
        }
    }

    /** 车机上插着处于可用状态（普通、USB 调试、USB 网卡）的华为 / 荣耀手机。 */
    private fun phonePresent(): Boolean {
        val standard = try {
            usbManager?.deviceList?.values?.any { UsbDescriber.phoneMode(it) in PRESENT_MODES } == true
        } catch (e: RuntimeException) { false }
        return standard || (io.github.gcbond.openhc.BuildConfig.ROOT_USB_FALLBACK && Build.VERSION.SDK_INT in 16..20 &&
            io.github.gcbond.openhc.platform.usb.RootUsbAccess.isPhonePresent())
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        // 先置位：服务起来时据此决定留在前台还是退出。
        wantsForeground = true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, ConnectionService::class.java))
            true
        } catch (e: RuntimeException) {
            // 例如安卓 12 起应用在后台时不能起前台服务。
            DiagLog.e(TAG, "起不了前台服务", e)
            wantsForeground = false
            false
        }
    }

    private fun releaseForeground() {
        if (!wantsForeground) return
        wantsForeground = false
        notifyHost()
    }

    private fun notifyHost() {
        mainHandler.post { for (listener in hostListeners) listener.onControllerChanged() }
    }

    // ---------------------------------------------------------------- 工具

    private fun apply(signal: ConnectionSignal) {
        val before = mutableState.value
        val after = ConnectionReducer.reduce(before, signal)
        if (after == before) return
        mutableState.value = after
        // 回控刚就绪：清一次本地触摸状态，就绪前按下的手指不会接着发 MOVE。
        if (after.inputReady && !before.inputReady) mutableTouchResets.update { it + 1 }
        if (after.phase != before.phase || after.step != before.step) {
            DiagLog.i(TAG, "状态 ${before.phase}/${before.step} → ${after.phase}/${after.step}")
            notifyHost()
        }
    }

    private fun post(block: () -> Unit) {
        handler.post(block)
    }

    private fun WiredState.toProgress(): WiredProgress? = when (this) {
        WiredState.Idle -> null
        WiredState.WaitingForPhone -> WiredProgress.WaitingForPhone
        WiredState.UsbDebuggingOn -> WiredProgress.UsbDebuggingOn
        is WiredState.WaitingForUsbPermission -> WiredProgress.WaitingForUsbPermission(forNetwork = stage == UsbStage.USB_NETWORK)
        WiredState.SendingCarInfo -> WiredProgress.SendingCarInfo
        is WiredState.WaitingForPhoneSwitch -> WiredProgress.WaitingForPhoneSwitch(slow)
        WiredState.OpeningNetwork -> WiredProgress.OpeningNetwork
        is WiredState.Connected -> WiredProgress.NetworkReady
        is WiredState.Ended -> WiredProgress.Ended(reason, replugRequired, detail)
    }

    /** 选一个空闲端口作控制监听端口（配置要求具体端口）。之后执行器在同一端口上开监听，中间被占的概率可以忽略。 */
    @Throws(IOException::class)
    private fun pickControlPort(): Int {
        // 不能用 use{}：ServerSocket 实现 Closeable 是 API 19 才有，安卓 4.1 上会 ClassCastException。
        val probe = ServerSocket()
        try {
            probe.reuseAddress = true
            probe.bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), 0))
            return probe.localPort
        } finally {
            try {
                probe.close()
            } catch (ignored: IOException) {
            }
        }
    }

    companion object {
        private const val TAG = "OpenHC-Connection"
        private const val TAG_SESSION = "OpenHC-Session"

        /** 车机在 USB 网卡上的地址：carInfo 里这个字段定长 14 个字符，取 192.168.66.x 里正好 14 个字符的一个。 */
        const val CAR_IP = "192.168.66.150"
        private val CAR_ADDRESS =
            InetAddress.getByAddress(CAR_IP.split('.').map { it.toInt().toByte() }.toByteArray()) as Inet4Address

        private const val VPN_SESSION_NAME = "OpenHC"
        private const val TRUST_DIR = "trust"

        /** 执行器收尾后再等这么久才停有线链路，让 TEARDOWN 等最后几个包经 USB 发出去。 */
        private const val LINK_DRAIN_MS = 200L

        /** 停有线会话后等它报结束的上限。 */
        private const val WIRED_STOP_TIMEOUT_MS = 15_000L

        /** 手机要连续拔下这么久，才自动开始下一次连接。 */
        private const val REPLUG_ABSENT_MS = 5_000L
        private const val GATE_POLL_MS = 500L
        private const val WATCH_SLICE_MS = 60_000L

        /** 投屏持续一段时间后才认为连接稳定，避免瞬时 PROJECTING 把失败环预算清零。 */
        private const val PROJECTION_STABLE_RESET_MS = 30_000L

        private const val FOREGROUND_FAILED = "前台服务启动失败"

        private val PRESENT_MODES = setOf(PhoneUsbMode.NORMAL, PhoneUsbMode.USB_DEBUGGING, PhoneUsbMode.NCM)
    }
}
