package io.github.gcbond.openhc.platform.media

/** 可回退的播放策略；不改变手机音频编码、采样率或声道。 */
enum class AudioPlaybackMode(val key: String) {
    CLASSIC("classic"),
    STABLE("stable");

    fun tuning(
        extraDelayMillis: Int = 0,
        lowLatency: Boolean = true,
        mediaStream: Int = AudioStreamChoice.AUTO,
        navigationStream: Int = AudioStreamChoice.AUTO,
    ): AudioTuning = if (this == STABLE) {
        AudioTuning(
            startMillis = 120, targetMillis = 160, maxMillis = 400,
            trackMillis = 80, trimHoldMillis = 4_000, trimSpacingMillis = 500,
            trimStepMillis = 5, startWindowMillis = 0,
            extraDelayMillis = extraDelayMillis, lowLatency = lowLatency,
            mediaStream = mediaStream, navigationStream = navigationStream,
            transitionMillis = 5, playbackMode = this,
        )
    } else {
        AudioTuning(
            extraDelayMillis = extraDelayMillis, lowLatency = lowLatency,
            mediaStream = mediaStream, navigationStream = navigationStream,
        )
    }

    companion object {
        fun parse(key: String?): AudioPlaybackMode = entries.firstOrNull { it.key == key } ?: CLASSIC
    }
}
