package io.github.gcbond.openhc.platform.media

import kotlin.test.*

class PlaybackHeadWatchTest {
    @Test fun onlyContinuousStallsQualify() {
        val watch = PlaybackHeadWatch()
        assertFalse(watch.stalled(20, 0))
        assertFalse(watch.stalled(20, 249))
        assertTrue(watch.stalled(20, 250))
        watch.reset()
        assertFalse(watch.stalled(20, 600))
    }

    @Test fun wrapIsProgress() {
        val watch = PlaybackHeadWatch()
        assertFalse(watch.stalled(0xffffffffL, 0))
        assertFalse(watch.stalled(0, 300))
        assertFalse(watch.stalled(1, 600))
    }
}
