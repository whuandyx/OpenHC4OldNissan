package io.github.gcbond.openhc.platform.net.tcp

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReceiveGapRecoveryTest {
    @Test fun missingHeadCanRecoverWhenOutOfOrderBufferIsFull() {
        val buffer = ReceiveBuffer(12)
        buffer.reset(100)
        buffer.receive(104, ByteArray(12) { (it + 4).toByte() }, 0, 12)
        assertEquals(100, buffer.rcvNxt)
        buffer.receive(100, byteArrayOf(0, 1, 2, 3), 0, 4)
        val out = ByteArray(16)
        val first = buffer.drain(out, 0, out.size)
        assertTrue(first >= 4, "乱序缓存满后，补洞段仍必须可以推进，否则此 TCP 连接永久断流")
        assertTrue(buffer.bufferedBytes() <= 12)
        // 被挤出的乱序段尚未累计确认，发送端重传后必须能恢复完整顺序。
        buffer.receive(104, ByteArray(12) { (it + 4).toByte() }, 0, 12)
        val rest = buffer.drain(out, first, out.size - first)
        assertEquals(16, first + rest)
        assertContentEquals(ByteArray(16) { it.toByte() }, out)
    }
}
