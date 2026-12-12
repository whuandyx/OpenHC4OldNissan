package io.github.gcbond.openhc.input

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class NissanKeyLinesTest {
    @Test fun kitKatEagainIsIdleButRealSocketFailuresAreNotMasked() {
        assertTrue(isLegacySocketReadTimeout(java.io.IOException("Try again")))
        assertTrue(isLegacySocketReadTimeout(java.net.SocketTimeoutException("timeout")))
        assertTrue(isLegacySocketReadTimeout(java.io.IOException("Resource temporarily unavailable")))
        assertFalse(isLegacySocketReadTimeout(java.io.IOException("Connection reset by peer")))
        assertFalse(isLegacySocketReadTimeout(java.io.IOException("Bad file number")))
    }
    @Test fun fragmentsAcrossTimeoutsKeepTheWholeLine() {
        val lines = NissanKeyLines()
        val a = "KEY 2".toByteArray()
        assertEquals(emptyList(), lines.accept(a, a.size))
        assertEquals(emptyList(), lines.accept(byteArrayOf(), 0))
        val b = "7 4\r\nCORE_READY\n".toByteArray()
        assertEquals(listOf("KEY 27 4", "CORE_READY"), lines.accept(b, b.size))
    }
    @Test fun rejectsEntireOversizeAndNonAsciiLinesBeforeResuming() {
        val lines = NissanKeyLines()
        val oversized = ("x".repeat(129) + "KEY 27 4\nKEY 26 1\n").toByteArray()
        assertEquals(listOf("KEY 26 1"), lines.accept(oversized, oversized.size))
        val bad = byteArrayOf(0xff.toByte(), 10) + "READY 700\n".toByteArray()
        assertEquals(listOf("READY 700"), lines.accept(bad, bad.size))
    }
}
