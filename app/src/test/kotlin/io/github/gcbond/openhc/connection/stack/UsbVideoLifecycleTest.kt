package io.github.gcbond.openhc.connection.stack

import io.github.gcbond.openhc.core.session.*
import io.github.gcbond.openhc.platform.net.*
import io.github.gcbond.openhc.platform.net.stack.UserSpaceStack
import io.github.gcbond.openhc.platform.net.tcp.TcpConnection
import io.github.gcbond.openhc.platform.net.tcp.TcpHeader
import io.github.gcbond.openhc.platform.net.tcp.TcpTuple
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Collections
import kotlin.test.*

/** 真实 NTB/Ethernet/TCP + 独立视频 worker，验证关闭顺序和清理超时，不依赖 Android/真实 USB。 */
class UsbVideoLifecycleTest {
    private val car = byteArrayOf(192.toByte(), 168.toByte(), 66, 150.toByte())
    private val phone = byteArrayOf(192.toByte(), 168.toByte(), 66, 1)
    private fun ByteArray.putU16be(at: Int, value: Int) {
        this[at] = (value ushr 8).toByte(); this[at + 1] = value.toByte()
    }

    private inner class Peer : NtbPort, NtbPortError {
        private val stack = UserSpaceStack(phone)
        private val incoming = LinkedBlockingQueue<ByteArray>()
        private var connection: TcpConnection? = null
        private var resetBlock: ByteArray? = null
        private var resetRead = false
        @Volatile var sendFailuresRemaining = 0
        @Volatile var configuredSendFailure: NtbSendFailure? = null
        @Volatile var reclaimResult = false
        @Volatile var reclaimCalls = 0
        @Volatile var blockNextSend = false
        val sendEntered = CountDownLatch(1)
        val releaseSend = CountDownLatch(1)
        private val sendBlockClaimed = AtomicBoolean(false)
        @Volatile override var lastError: String? = null
        @Volatile override var lastSendFailure: NtbSendFailure? = null
        val sendAttempts = Collections.synchronizedList(mutableListOf<ByteArray>())
        val successfulSends = Collections.synchronizedList(mutableListOf<ByteArray>())
        val tcpPayloadsFromCar = Collections.synchronizedList(mutableListOf<ByteArray>())
        val resetQueued = CountDownLatch(1)
        override val receiveSize = 65535
        override val outLayout = NtbOutLayout.DEFAULT
        override val maxOutBlockLength = 65535
        override val zlpPacketSize = 0
        private fun now() = System.nanoTime() / 1_000_000
        @Synchronized fun connect() {
            connection = checkNotNull(stack.connectTcp(TcpTuple.bytesToInt(car, 0), 7001, now()))
            flush()
        }
        @Synchronized fun video(bytes: ByteArray) {
            assertEquals(bytes.size, stack.writeTcp(checkNotNull(connection).tuple, bytes, 0, bytes.size, now()))
            flush()
        }
        @Synchronized fun eof() { stack.closeTcp(checkNotNull(connection).tuple, now()); flush() }
        @Synchronized fun reset() {
            val tuple = checkNotNull(connection).tuple
            val packet = ByteArray(40)
            packet[0] = 0x45; packet[8] = 64; packet[9] = 6
            packet.putU16be(2, packet.size)
            phone.copyInto(packet, 12); car.copyInto(packet, 16)
            packet.putU16be(10, InternetChecksum.compute(packet, 0, 20))
            packet.putU16be(20, tuple.localPort); packet.putU16be(22, tuple.remotePort)
            packet[32] = 0x50; packet[33] = 0x04
            packet.putU16be(36, InternetChecksum.transport(packet, 0))
            val block = frame(packet)
            resetBlock = block
            incoming.add(block)
        }
        private fun frame(packet: ByteArray): ByteArray {
            val frame = ByteArray(14 + packet.size)
            Ethernet.writeHeader(frame, 0, EthernetEndpoint.DEFAULT_CAR_MAC, byteArrayOf(2, 0, 0, 0, 0, 2), Ethernet.TYPE_IPV4)
            packet.copyInto(frame, 14)
            return Ntb16.frame(frame, 0, frame.size, outLayout, 0, 0)
        }
        private fun flush() {
            stack.onTick(now())
            for (packet in stack.takeOutboundPackets()) incoming.add(frame(packet))
        }
        override fun receive(buffer: ByteArray, timeoutMs: Int): Int {
            // 进入下一次 receive 表明上块已由真实 receiveLoop 拆包并交入协议队列。
            if (resetRead) { resetQueued.countDown(); resetRead = false }
            val block = incoming.poll(minOf(timeoutMs, 20).toLong(), TimeUnit.MILLISECONDS) ?: return 0
            if (block === resetBlock) resetRead = true
            block.copyInto(buffer)
            return block.size
        }
        override fun send(buffer: ByteArray, length: Int, timeoutMs: Int): Boolean {
            val copy = buffer.copyOfRange(0, length)
            sendAttempts += copy
            if (sendFailuresRemaining > 0) {
                sendFailuresRemaining--
                lastSendFailure = NtbSendFailure.RETRYABLE
                return false
            }
            configuredSendFailure?.let {
                lastSendFailure = it
                return false
            }
            lastSendFailure = null
            if (blockNextSend && sendBlockClaimed.compareAndSet(false, true)) {
                sendEntered.countDown()
                check(releaseSend.await(3, TimeUnit.SECONDS))
            }
            synchronized(this) {
                successfulSends += copy
                Ntb16.parse(buffer, 0, length) { data, offset, size ->
                    if (Ethernet.etherType(data, offset) == Ethernet.TYPE_IPV4) {
                        val ipOffset = offset + Ethernet.HEADER_LENGTH
                        val ipHeader = Ipv4.headerLength(data, ipOffset)
                        val tcpOffset = ipOffset + ipHeader
                        val tcpLength = Ipv4.totalLength(data, ipOffset) - ipHeader
                        val tcp = TcpHeader.parse(data, tcpOffset, tcpLength)
                        if (tcp != null && tcpLength > tcp.headerLength) {
                            tcpPayloadsFromCar += data.copyOfRange(
                                tcpOffset + tcp.headerLength,
                                tcpOffset + tcpLength,
                            )
                        }
                        stack.onIpv4Packet(data, offset + 14, size - 14, now())
                    }
                }
                // The fake phone consumes the car->phone stream immediately, so this peer's own
                // bounded receive window does not hide the runner's partial-write behavior.
                val drain = ByteArray(8192)
                while ((connection?.read(drain) ?: 0) > 0) { }
                flush()
            }
            return true
        }

        @Synchronized override fun reclaim(): Boolean {
            reclaimCalls++
            return reclaimResult
        }
    }

    private class Logic(private val work: (ByteArray) -> Unit) : SessionLogic, VideoWorkSession {
        var burst: CountDownLatch? = null
        var progressCalls = 0
        val listening = CountDownLatch(1)
        val connected = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val order = Collections.synchronizedList(mutableListOf<String>())
        val errors = Collections.synchronizedList(mutableListOf<String>())
        @Volatile override var isEnded = false
        override val nextTickAtMillis: Long? = null
        override fun start(nowMillis: Long) = listOf(SessionAction.Listen(1, SessionChannel.VIDEO, "0.0.0.0", 7001, 2))
        override fun onListening(id: Int, port: Int, nowMillis: Long): List<SessionOutput> { listening.countDown(); return emptyList() }
        override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long): List<SessionOutput> { connected.countDown(); return emptyList() }
        override fun onConnected(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = error("VIDEO 必须走独立线程")
        override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onTick(nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onIoError(id: Int, message: String, nowMillis: Long): List<SessionOutput> {
            errors += message
            order += "error"; isEnded = true; closed.countDown(); return emptyList()
        }
        override fun onClosed(id: Int, nowMillis: Long): List<SessionOutput> {
            order += "EOF"; isEnded = true; closed.countDown(); return emptyList()
        }
        override fun stop(nowMillis: Long): List<SessionOutput> { isEnded = true; return emptyList() }
        override fun prepareVideoWork(id: Int, data: ByteArray, offset: Int, length: Int) = VideoWork(
            { if (!isEnded) { val bytes = data.copyOfRange(offset, offset + length); work(bytes); order += String(bytes) } },
            { error -> if (error != null && !isEnded) { order += "parser-error"; isEnded = true; closed.countDown() } else if (error == null) progressCalls++; emptyList() },
            cumulativeProgress = burst != null,
        ).also { burst?.countDown() }
    }

    private fun start(
        logic: Logic,
        peer: Peer,
        grace: Long = 500,
        maxQueuedFrames: Int = 256,
        maxQueuedBlocks: Int = 128,
        logs: MutableList<String>? = null,
    ): UsbSocketRunner {
        val capturedLogs = logs ?: Collections.synchronizedList(mutableListOf<String>())
        val runner = UsbSocketRunner(
            logic,
            {},
            peer,
            car,
            UsbSocketRunner.Options(
                stopGraceMillis = grace,
                maxQueuedFrames = maxQueuedFrames,
                maxQueuedFrameBytes = maxQueuedFrames * 2048,
                maxQueuedBlocks = maxQueuedBlocks,
                log = { capturedLogs += it },
            ),
        )
        runner.start()
        assertTrue(logic.listening.await(2, TimeUnit.SECONDS))
        peer.connect()
        if (!logic.connected.await(2, TimeUnit.SECONDS)) {
            runner.close()
            fail("握手失败：${capturedLogs.joinToString("\n")}；runner failure=${runner.failure}")
        }
        return runner
    }

    @Test fun burstWhileProtocolIsBusyDrainsProgressBeforeFin() {
        val release = CountDownLatch(1)
        val processed = CountDownLatch(24)
        val prepared = CountDownLatch(24)
        val logic = Logic { check(release.await(5, TimeUnit.SECONDS)); processed.countDown() }
        logic.burst = prepared
        val peer = Peer()
        val runner = start(logic, peer)
        try {
            repeat(24) { peer.video("x".toByteArray()) }
            assertTrue(prepared.await(3, TimeUnit.SECONDS))
            runner.submit {
                release.countDown()
                check(processed.await(3, TimeUnit.SECONDS))
                emptyList()
            }
            peer.eof()
            assertTrue(logic.closed.await(5, TimeUnit.SECONDS))
            assertTrue(runner.awaitTermination(2000))
            assertEquals(List(24) { "x" } + "EOF", logic.order.toList())
            assertTrue(logic.progressCalls in 1..2)
            assertNull(runner.failure)
        } finally { release.countDown(); runner.close() }
    }

    @Test fun videoFinWaitsForAllQueuedBytesAndClosesExactlyOnce() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val logic = Logic { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
        val peer = Peer()
        val runner = start(logic, peer)
        try {
            peer.video("first".toByteArray())
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            peer.video("second".toByteArray())
            peer.eof()
            assertFalse(logic.closed.await(100, TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue(logic.closed.await(2, TimeUnit.SECONDS))
            assertTrue(runner.awaitTermination(2000))
            assertEquals(listOf("first", "second", "EOF"), logic.order.toList())
        } finally { release.countDown(); runner.close() }
    }

    @Test fun blockedVideoWorkerKeepsRunnerUnterminatedAfterProtocolExits() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val logic = Logic { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
        val peer = Peer()
        val runner = start(logic, peer, grace = 20)
        try {
            peer.video(byteArrayOf(1))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            runner.stop()
            assertFalse(runner.awaitTermination(100))
            assertFalse(runner.isTerminated)
            release.countDown()
            assertTrue(runner.awaitTermination(2000))
            assertTrue(runner.isTerminated)
            assertEquals(emptyList(), logic.order.filter { it == "EOF" || it == "parser-error" })
        } finally { release.countDown(); runner.close() }
    }

    @Test fun boundedInboundBackpressureDoesNotDeadlockStop() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val logic = Logic { }
        val peer = Peer()
        val runner = start(logic, peer, maxQueuedFrames = 1)
        try {
            runner.submit {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                emptyList()
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            repeat(4) { peer.video(byteArrayOf(it.toByte())) }
            Thread.sleep(100)
            runner.stop()
            assertFalse(runner.awaitTermination(100), "协议任务仍在阻塞时不应假报已终止")
            release.countDown()
            assertTrue(runner.awaitTermination(2000), "接收线程在有界队列等待时 stop 不应死锁")
        } finally {
            release.countDown()
            runner.close()
        }
    }

    @Test fun blockedUsbOutDoesNotBlockVideoErrorControlTaskWhenInboundIsFull() {
        val entered = CountDownLatch(1)
        val releaseVideo = CountDownLatch(1)
        val logic = Logic {
            entered.countDown()
            check(releaseVideo.await(3, TimeUnit.SECONDS))
            error("bad encrypted video")
        }
        val peer = Peer()
        val logs = Collections.synchronizedList(mutableListOf<String>())
        val runner = start(
            logic,
            peer,
            maxQueuedFrames = 1,
            maxQueuedBlocks = 1,
            logs = logs,
        )
        try {
            // Keep one USB OUT write synchronously blocked while the protocol thread receives
            // video frames. A later ACK fills the one-block queue, and the raw-frame queue then
            // reaches its bound; the worker's error callback must still be accepted immediately.
            peer.blockNextSend = true
            runner.submit { listOf(SessionAction.Write(2, "block-out".toByteArray())) }
            assertTrue(peer.sendEntered.await(2, TimeUnit.SECONDS))
            peer.video(byteArrayOf(1))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            repeat(12) { peer.video(byteArrayOf((it + 2).toByte())) }
            assertTrue(
                eventually(2_000) {
                    logs.contains("incident:transport_outbound_overflow") &&
                        logs.contains("incident:transport_inbound_backpressure")
                },
                "测试没有形成 OUT→入站背压：${logs.joinToString(" | ")}",
            )
            val submitStarted = System.nanoTime()
            runner.submit { emptyList() }
            val submitElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - submitStarted)
            assertTrue(submitElapsedMs < 500, "普通控制任务不能在入站队列满时阻塞 $submitElapsedMs ms")
            assertTrue(eventually(500) { logs.contains("incident:transport_control_overflow") })

            releaseVideo.countDown()
            assertTrue(logic.closed.await(2, TimeUnit.SECONDS), "视频错误回调不应等待入站队列腾空")
            assertEquals(listOf("parser-error"), logic.order.toList())
            peer.releaseSend.countDown()
            assertTrue(runner.awaitTermination(2_000))
        } finally {
            releaseVideo.countDown()
            peer.releaseSend.countDown()
            runner.close()
        }
    }

    @Test fun parserFailureIsNotOverwrittenByAnEarlierQueuedTcpReset() {
        val entered = CountDownLatch(1)
        val releaseVideo = CountDownLatch(1)
        val protocolEntered = CountDownLatch(1)
        val releaseProtocol = CountDownLatch(1)
        val videoThread = java.util.concurrent.atomic.AtomicReference<Thread>()
        val logic = Logic {
            videoThread.set(Thread.currentThread()); entered.countDown()
            check(releaseVideo.await(3, TimeUnit.SECONDS))
            throw IllegalStateException("bad encrypted video")
        }
        val peer = Peer()
        val runner = start(logic, peer)
        try {
            peer.video(byteArrayOf(1))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            runner.submit {
                protocolEntered.countDown(); check(releaseProtocol.await(3, TimeUnit.SECONDS)); emptyList()
            }
            assertTrue(protocolEntered.await(2, TimeUnit.SECONDS))
            peer.reset()
            assertTrue(peer.resetQueued.await(2, TimeUnit.SECONDS))
            releaseVideo.countDown()
            videoThread.get().join(2000)
            assertFalse(videoThread.get().isAlive)
            releaseProtocol.countDown()
            assertTrue(logic.closed.await(2, TimeUnit.SECONDS))
            assertTrue(runner.awaitTermination(2000))
            assertEquals(listOf("parser-error"), logic.order.toList(), "I/O errors=${logic.errors}")
        } finally { releaseVideo.countDown(); releaseProtocol.countDown(); runner.close() }
    }

    @Test fun failedUsbWriteRetriesTheSameFifoBlockWithoutDroppingIt() {
        val logic = Logic { }
        val peer = Peer()
        val runner = start(logic, peer)
        try {
            val before = peer.sendAttempts.size
            peer.sendFailuresRemaining = 2
            runner.submit { listOf(SessionAction.Write(2, "fifo-write".toByteArray())) }
            assertTrue(
                eventually(2000) { peer.successfulSends.size > 0 && peer.sendAttempts.size >= before + 3 },
                "发送线程没有在失败后重试队首块",
            )
            val attempts = peer.sendAttempts.toList().drop(before)
            assertTrue(attempts[0].contentEquals(attempts[1]), "失败重试不应更换队首块")
            assertTrue(attempts[1].contentEquals(attempts[2]), "第二次失败也应重试同一块")
        } finally { runner.close() }
    }

    @Test fun partialUsbWriteEndsLinkWithoutRetryingWholeNtb() {
        val logic = Logic { }
        val peer = Peer()
        val runner = start(logic, peer)
        try {
            val before = peer.sendAttempts.size
            peer.configuredSendFailure = NtbSendFailure.PARTIAL
            runner.submit { listOf(SessionAction.Write(2, "partial".toByteArray())) }
            assertTrue(eventually(2000) { runner.linkLost }, "短写后应立即结束链路")
            assertNotNull(runner.failure, "链路失败必须让上层可观测，不能只设置 linkLost")
            assertEquals(before + 1, peer.sendAttempts.size, "已经部分写出的 NTB 不得整块重试")
            assertTrue(runner.awaitTermination(2000))
        } finally {
            runner.close()
        }
    }

    @Test fun unknownUsbWriteEndsLinkWithoutRetryingWholeNtb() {
        val logic = Logic { }
        val peer = Peer()
        val logs = Collections.synchronizedList(mutableListOf<String>())
        val runner = start(logic, peer, logs = logs)
        try {
            val before = peer.sendAttempts.size
            peer.configuredSendFailure = NtbSendFailure.UNKNOWN
            runner.submit { listOf(SessionAction.Write(2, "unknown".toByteArray())) }
            assertTrue(eventually(2000) { runner.linkLost }, "状态未知的短写不能整块重试")
            assertNotNull(runner.failure, "状态未知的 OUT 失败必须让上层可观测")
            assertEquals(before + 1, peer.sendAttempts.size, "状态未知时不得重发整块 NTB")
            assertTrue(logs.any { it == "incident:transport_usb_unknown_write" })
            assertTrue(runner.awaitTermination(2000))
        } finally {
            runner.close()
        }
    }

    @Test fun permanentUsbOutFailureUsesOneReclaimThenEndsAndWakesRunner() {
        val logic = Logic { }
        val peer = Peer()
        val logs = Collections.synchronizedList(mutableListOf<String>())
        val runner = UsbSocketRunner(
            logic,
            {},
            peer,
            car,
            UsbSocketRunner.Options(
                startupGraceMillis = 0,
                maxConsecutiveUsbSendErrors = 3,
                minSendErrorDurationMillis = 0,
                log = { logs += it },
            ),
        )
        runner.start()
        assertTrue(logic.listening.await(2, TimeUnit.SECONDS))
        peer.connect()
        assertTrue(logic.connected.await(2, TimeUnit.SECONDS))
        try {
            peer.configuredSendFailure = NtbSendFailure.RETRYABLE
            runner.submit { listOf(SessionAction.Write(2, "stalled".toByteArray())) }
            assertTrue(eventually(3000) { runner.linkLost }, "永久 OUT 失败不能无限重试")
            assertNotNull(runner.failure, "永久 OUT 失败必须让上层可观测")
            assertEquals(1, peer.reclaimCalls, "IN/OUT 失败共享一次 reclaim 闸门")
            assertTrue(peer.sendAttempts.size >= 3)
            assertTrue(runner.awaitTermination(2000), "链路失败应唤醒并结束协议线程")
            assertTrue(logs.any { it == "incident:transport_send_stall" })
        } finally {
            runner.close()
        }
    }

    @Test fun partialSessionWriteIsRetainedUntilTcpWindowReopens() {
        val logic = Logic { }
        val peer = Peer()
        val runner = start(logic, peer)
        val expected = ByteArray(100_000) { (it * 7).toByte() }
        try {
            runner.submit { listOf(SessionAction.Write(2, expected)) }
            assertTrue(
                eventually(5000) {
                    synchronized(peer.tcpPayloadsFromCar) { peer.tcpPayloadsFromCar.sumOf { it.size } } >= expected.size
                },
                "发送缓冲部分接受后，暂存尾部未在 ACK 后继续发送",
            )
            val actual = ByteArrayOutputStream()
            for (payload in synchronized(peer.tcpPayloadsFromCar) { peer.tcpPayloadsFromCar.toList() }) actual.write(payload, 0, payload.size)
            assertTrue(actual.toByteArray().copyOfRange(0, expected.size).contentEquals(expected))
        } finally { runner.close() }
    }

    private fun eventually(timeoutMillis: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }
}
