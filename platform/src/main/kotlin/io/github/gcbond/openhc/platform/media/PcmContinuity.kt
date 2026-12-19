package io.github.gcbond.openhc.platform.media

/** 稳定 PCM 的短断供保护。只补有限静音，不改变真实采样的播放速率。由播放线程独占。 */
internal class PcmContinuity(sampleRate: Int, trackFrames: Int) {
    val prefillFrames = minOf(trackFrames / 2, AudioTuning.framesFor(sampleRate, 60)).coerceAtLeast(1)
    // Two 10 ms polls of reserve before padding. A late packet can still fill the track.
    val guardFrames = AudioTuning.framesFor(sampleRate, 20)
    val pauseFrames = AudioTuning.framesFor(sampleRate, 10)
    val maxSilenceFrames = AudioTuning.framesFor(sampleRate, 200)
    val chunkFrames = AudioTuning.framesFor(sampleRate, 10)
    var primedFrames = 0
        private set
    var silenceFrames = 0
        private set

    fun prefillNeeded(availableFrames: Int): Int = minOf(availableFrames, (prefillFrames - primedFrames).coerceAtLeast(0))
    fun primed(frames: Int) { require(frames >= 0); primedFrames += frames }
    val ready: Boolean get() = primedFrames >= prefillFrames

    /** 队列空而音轨仍有余量时不补；最多填 200ms，然后允许长停顿正常暂停。 */
    fun silenceNeeded(pendingFrames: Long): Int =
        if (pendingFrames > guardFrames) 0 else minOf(chunkFrames, (maxSilenceFrames - silenceFrames).coerceAtLeast(0))
    fun padded(frames: Int) { require(frames >= 0); silenceFrames += frames }
    fun shouldPause(pendingFrames: Long): Boolean = silenceFrames >= maxSilenceFrames && pendingFrames <= pauseFrames

    /** 真实声音到来后重新计短断供预算；返回刚才补过的静音帧数。 */
    fun realData(): Int = silenceFrames.also { silenceFrames = 0 }
    fun paused() { primedFrames = 0 }
}
