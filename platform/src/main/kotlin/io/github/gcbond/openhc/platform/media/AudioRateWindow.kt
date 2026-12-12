package io.github.gcbond.openhc.platform.media

/** 仅诊断累计帧计数的时钟速率；不调整播放速度。调用方在 flush/换轨时 reset。 */
internal class AudioRateWindow(private val unsignedHead: Boolean = false, private val minimumMillis: Long = 1000) {
    data class Sample(val framesPerSecond: Long, val millis: Long, val atMillis: Long)
    private var since: Long? = null
    private var frames = 0L
    var latest: Sample? = null
        private set

    fun reset() { since = null; latest = null }

    fun observe(nowMillis: Long, totalFrames: Long): Sample? {
        val start = since
        if (start == null || nowMillis < start) {
            since = nowMillis
            frames = totalFrames
            latest = null
            return null
        }
        val elapsed = nowMillis - start
        if (elapsed < minimumMillis) return latest
        val delta = if (unsignedHead) (totalFrames - frames) and 0xffff_ffffL else totalFrames - frames
        latest = if (delta >= 0) Sample(delta * 1000 / elapsed, elapsed, nowMillis) else null
        since = nowMillis
        frames = totalFrames
        return latest
    }
}
