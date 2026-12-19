package io.github.gcbond.openhc.platform.bluetooth

import kotlin.test.*

class AnwHandshakeTraceTest {
    @Test fun onlyFirstAndRespectValidLength() {
        val t = AnwHandshakeTrace()
        t.beforeWrite(100)
        t.beforeWrite(106)
        val data = ByteArray(24).apply { this[0] = 1; this[13] = 127 }
        val text = t.first(data, 12, 95, 108)!!
        assertTrue("fromTxMs=-5 queueMs=13 nearbyAt=-1 prefix=01000000" in text)
        assertNull(t.first(data, 12, 115, 120))
    }

    @Test fun neverDumpValidFrameOrText() {
        val data = "secret123456".toByteArray()
        val t = AnwHandshakeTrace()
        assertNull(t.first(data, 13, 0, 1))
        assertTrue("prefix=text" in t.first(data, 12, 0, 1)!!)
        data[0] = 127
        assertFalse("prefix" in AnwHandshakeTrace().first(data, 12, 0, 0)!!)
    }

    @Test fun locateEmbeddedHeader() {
        val data = ByteArray(15).apply { this[12] = 127 }
        val text = AnwHandshakeTrace().first(data, 15, 0, 1)!!
        assertTrue("fromTxMs=before" in text && "nearbyAt=12" in text)
        assertFalse("prefix" in text)
    }
}
