package io.github.gcbond.openhc.audio

import kotlin.test.*

class AudioGapTraceTest {
    @Test fun gapAcrossWrap() {
        val trace = AudioGapTrace()
        assertNull(trace.observe(1000, 65535, 0xfffffff0L, 7))
        assertEquals("audio_gap_ms=250 seq_delta=1 rtp_ticks_delta=32", trace.observe(1250, 0, 16, 7))
        assertNull(trace.observe(1499, 1, 32, 7))
        assertNull(trace.observe(2000, 1, 32, 8))
    }
}
