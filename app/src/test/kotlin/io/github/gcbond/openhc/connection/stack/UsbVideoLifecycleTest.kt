package io.github.gcbond.openhc.connection.stack

import io.github.gcbond.openhc.core.session.*
import io.github.gcbond.openhc.platform.net.*
import io.github.gcbond.openhc.platform.net.stack.UserSpaceStack
import io.github.gcbond.openhc.platform.net.tcp.TcpConnection
import io.github.gcbond.openhc.platform.net.tcp.TcpTuple
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.Collections
import kotlin.test.*

/** 真实 NTB/Ethernet/TCP + 独立视频 worker，验证关闭顺序和清理超时，不依赖 Android/真实 USB。 */
class UsbVideoLifecycleTest {
    private val car = byteArrayOf(192.toByte(), 168.toByte(), 66, 150.toByte())
    private val phone = byteArrayOf(192.toByte(), 168.toByte(), 66, 1)
    private fun ByteArray.putU16be(at: Int, value: Int) {
        this[at] = (value ushr 8).toByte(); this[at + 1] = value.toByte()
    }

    private inner class Peer : NtbPort {
        private val stack = UserSpaceStack(phone)
        private val incoming = LinkedBlockingQueue<ByteArray>()
        private var connection: TcpConnection? = null
        private var resetBlock: ByteArray? = null
        private var resetRead = false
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
        @Synchronized override fun send(buffer: ByteArray, length: Int, timeoutMs: Int): Boolean {
            Ntb16.parse(buffer, 0, length) { data, offset, size ->
                if (Ethernet.etherType(data, offset) == Ethernet.TYPE_IPV4) {
                    stack.onIpv4Packet(data, offset + 14, size - 14, now())
                }
            }
            flush()
            return true
        }
    }

    private class Logic(private val work: (ByteArray) -> Unit) : SessionLogic, VideoWorkSession {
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
            { error -> if (error != null && !isEnded) { order += "parser-error"; isEnded = true; closed.countDown() }; emptyList() },
        )
    }

    private fun start(logic: Logic, peer: Peer, grace: Long = 500): UsbSocketRunner {
        val logs = Collections.synchronizedList(mutableListOf<String>())
        val runner = UsbSocketRunner(logic, {}, peer, car, UsbSocketRunner.Options(stopGraceMillis = grace, log = { logs += it }))
        runner.start()
        assertTrue(logic.listening.await(2, TimeUnit.SECONDS))
        peer.connect()
        if (!logic.connected.await(2, TimeUnit.SECONDS)) {
            runner.close()
            fail("握手失败：${logs.joinToString("\n")}；runner failure=${runner.failure}")
        }
        return runner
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
}
