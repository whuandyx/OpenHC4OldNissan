package io.github.gcbond.openhc.platform.media

/** Sampled only while playing with no queued input. Every successful write resets the window. */
internal class PlaybackHeadWatch {
    private var previous = -1L
    private var since = 0L

    fun reset() { previous = -1L }

    fun stalled(head: Long, nowMs: Long): Boolean {
        if (previous != head) {
            previous = head
            since = nowMs
        }
        return nowMs - since >= 250
    }
}
