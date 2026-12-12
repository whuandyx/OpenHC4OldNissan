package io.github.gcbond.openhc.audio

/** 旧播放器 close 只是发停止请求；新播放器必须等 owner thread 报告 released。 */
internal enum class AudioReleaseGateDecision {
    READY,
    WAIT,
}

internal object AudioReleaseGatePolicy {
    fun shouldKeepPending(released: Boolean): Boolean = !released

    fun beforeCreate(pending: Boolean, released: Boolean): AudioReleaseGateDecision =
        if (pending && !released) AudioReleaseGateDecision.WAIT else AudioReleaseGateDecision.READY
}
