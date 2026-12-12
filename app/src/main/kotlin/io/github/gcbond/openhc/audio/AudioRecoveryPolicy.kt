package io.github.gcbond.openhc.audio

/**
 * 有界的本地音频播放器恢复策略。
 *
 * 这不是连接重连策略：只有播放器已经报告 fatal/dead，且又收到新的有效音频包时，
 * [AudioOutput] 才会使用它。正常的 [AudioPlayer.Event.Starved]、没有新包或会话结束
 * 都不满足恢复条件。
 */
internal data class AudioRecoveryState(
    val attempts: Int = 0,
    val lastAttemptAtMillis: Long = Long.MIN_VALUE,
    val awaitingReplacement: Boolean = false,
)

internal enum class AudioRecoveryDecision {
    ALLOW,
    NOT_FATAL,
    COOLDOWN,
    LIMIT,
}

internal object AudioRecoveryPolicy {
    /** 单一路声音在一次连接中最多替换两次，避免坏 HAL 触发无界建轨。 */
    const val MAX_ATTEMPTS = 2

    /** fatal 后给旧 native 资源和车机 HAL 留出收尾时间。 */
    const val COOLDOWN_MILLIS = 1_000L

    fun decideFatal(
        fatal: Boolean,
        state: AudioRecoveryState,
        nowMillis: Long,
    ): AudioRecoveryDecision {
        if (!fatal) return AudioRecoveryDecision.NOT_FATAL
        if (state.attempts >= MAX_ATTEMPTS) return AudioRecoveryDecision.LIMIT
        if (state.lastAttemptAtMillis != Long.MIN_VALUE &&
            nowMillis - state.lastAttemptAtMillis < COOLDOWN_MILLIS
        ) {
            return AudioRecoveryDecision.COOLDOWN
        }
        return AudioRecoveryDecision.ALLOW
    }

    fun recordAttempt(state: AudioRecoveryState, nowMillis: Long): AudioRecoveryState =
        state.copy(
            attempts = state.attempts + 1,
            lastAttemptAtMillis = nowMillis,
            awaitingReplacement = true,
        )

    fun decideReplacement(
        state: AudioRecoveryState,
        nowMillis: Long,
    ): AudioRecoveryDecision {
        if (!state.awaitingReplacement) return AudioRecoveryDecision.ALLOW
        if (state.lastAttemptAtMillis != Long.MIN_VALUE &&
            nowMillis - state.lastAttemptAtMillis < COOLDOWN_MILLIS
        ) {
            return AudioRecoveryDecision.COOLDOWN
        }
        // attempts 已在 fatal 对象被移出前记账；这里是在冷却结束后真正创建这一次
        // 替代播放器，即使这是最后一次预算也必须允许创建。若它再次 fatal，
        // decideFatal 会在下一次有效包上返回 LIMIT。
        return AudioRecoveryDecision.ALLOW
    }

    fun replacementCreated(state: AudioRecoveryState): AudioRecoveryState =
        state.copy(awaitingReplacement = false)

    fun healthy(): AudioRecoveryState = AudioRecoveryState()

    /** 替换播放器只复用同一条流的协商格式；格式改变走普通重建，不偷偷改速率/声道。 */
    fun retainsFormat(
        currentSampleRate: Int,
        currentChannels: Int,
        currentEncoding: String,
        replacementSampleRate: Int,
        replacementChannels: Int,
        replacementEncoding: String,
    ): Boolean = currentSampleRate == replacementSampleRate &&
        currentChannels == replacementChannels && currentEncoding == replacementEncoding
}
