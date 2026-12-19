package io.github.gcbond.openhc.platform.media

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WirelessTimingTest {
    @Test fun preserveBurstCapacityAndDelay() {
        val base = AudioPlaybackMode.STABLE.tuning()
        val w = base.forWirelessPlayback()
        assertEquals(320 * 48, w.startFrames(48000))
        assertEquals(360 * 48, w.targetFrames(48000))
        assertEquals(700 * 48, w.maxFrames(48000))
        assertEquals(80, w.trackMillis)
        assertEquals(400 * 48, base.maxFrames(48000))
        assertEquals(750 * 48, AudioPlaybackMode.STABLE.tuning(extraDelayMillis = 50).forWirelessPlayback().maxFrames(48000))
        assertEquals(380 * 48, AudioPlaybackMode.CLASSIC.tuning().forWirelessPlayback().startFrames(48000))
    }

    @Test fun windowKeepsBoundaryGapAndResetsExtrema() {
        val w = AudioTimingWindow()
        for (i in 0..95) w.arrival(i * 5L)
        for (i in 1..4) w.arrival(475 + i * 20L)
        w.arrival(2555)
        w.observeQueue(35)
        w.observeQueue(0)
        w.processed(14)
        w.processed(4)
        assertTrue(w.report().contains("gap_n=100 gap_p95_ms=5 gap_p99_ms=20 gap_max_ms=2000 queue_min_ms=0 process_max_ms=14"))
        w.arrival(4560)
        assertTrue(w.report().contains("gap_n=1 gap_p95_ms=>1000 gap_p99_ms=>1000 gap_max_ms=2005 queue_min_ms=na process_max_ms=0"))
    }
}
