package io.github.gcbond.openhc.platform.media

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AudioRateWindowTest {
    @Test fun distinguishesBurstInputFromNormalOutputClock() {
        val input = AudioRateWindow()
        val output = AudioRateWindow(true)
        input.observe(1000, 0); output.observe(1000, 0)
        assertEquals(96000L, input.observe(2000, 96000)!!.framesPerSecond)
        assertEquals(48000L, output.observe(2000, 48000)!!.framesPerSecond)
    }

    @Test fun accountsForHeadWrapAndResetsAfterFlush() {
        val output = AudioRateWindow(true)
        output.observe(1000, 0xffff_ffffL - 23999)
        assertEquals(48000L, output.observe(2000, 24000)!!.framesPerSecond)
        output.reset()
        assertNull(output.observe(2100, 0))
        assertNull(output.observe(2500, 19200))
        assertEquals(48000L, output.observe(3100, 48000)!!.framesPerSecond)
    }

    @Test fun shortWindowsAndResetCountersDoNotInventAcceleration() {
        val input = AudioRateWindow()
        assertNull(input.observe(0, 50000))
        assertNull(input.observe(999, 98000))
        assertNull(input.observe(1000, 0))
        assertEquals(48000L, input.observe(2000, 48000)!!.framesPerSecond)
    }
}
