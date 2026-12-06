package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.session.EndReason
import io.github.gcbond.openhc.platform.usb.WiredEndReason

/**
 * 有线连接的有限自动恢复策略。
 *
 * 这是纯逻辑：它不创建连接，也不改变 [ReplugGate]。尤其是已经成功发过 carInfo 的 attempt，
 * 必须由调用方传入 `replugRequired = true`，此策略会拒绝恢复，把控制权留给既有拔线重插闸门。
 */
data class WiredRecoveryConfig(
    val enabled: Boolean = false,
    val maxRetries: Int = WiredRecoveryConfig.DEFAULT_MAX_RETRIES,
    val backoffMillis: List<Long> = DEFAULT_BACKOFF_MILLIS,
) {
    val boundedMaxRetries: Int get() = maxRetries.coerceIn(0, MAX_RETRIES)

    companion object {
        const val DEFAULT_MAX_RETRIES = 3
        const val MAX_RETRIES = 3
        val DEFAULT_BACKOFF_MILLIS: List<Long> = listOf(2_000L, 5_000L, 10_000L)
    }
}

/** 一次允许的自动恢复计划；[retryNumber] 从 1 开始。 */
data class WiredRecoveryPlan(val retryNumber: Int, val delayMillis: Long)

/**
 * 判断某次已经完整收尾的 attempt 是否可以有限自动再试。
 *
 * `phonePresent`、`gateOpen` 和 `connectionWanted` 由调度线程在旧资源完全收尾后采样；因此策略
 * 不会把「等拔线」或「用户已经停止」误当作瞬时故障。认证、授权、明确配置/能力问题以及投屏主动
 * 结束均不属于可恢复错误。
 */
object WiredRecoveryPolicy {

    /**
     * 设置刷新后的状态转换。WAITING 已经预留的最后一次重试在 `used == maxRetries` 时仍保留；
     * EXHAUSTED 是本轮的终态，调高设置上限也不应由后台/USB 事件偷偷复活，只能由手动 start 清零。
     */
    fun refreshedStatus(
        current: RecoveryStatus,
        retriesUsed: Int,
        maxRetries: Int,
        enabled: Boolean,
    ): RecoveryStatus = when {
        !enabled -> RecoveryStatus.IDLE
        current == RecoveryStatus.EXHAUSTED -> RecoveryStatus.EXHAUSTED
        retriesUsed > maxRetries -> RecoveryStatus.EXHAUSTED
        current == RecoveryStatus.WAITING -> RecoveryStatus.WAITING
        else -> RecoveryStatus.IDLE
    }

    /** 已耗尽时只允许明确按钮（或显式 retryNow，不走此入口）重置；USB/前台事件必须忽略。 */
    fun blocksAutomaticTrigger(status: RecoveryStatus, trigger: StartTrigger): Boolean =
        status == RecoveryStatus.EXHAUSTED && trigger != StartTrigger.BUTTON

    /** 设置刷新主动取消了待恢复后，任何非按钮触发都必须等用户明确重新开始。 */
    fun blocksAfterRecoveryCancel(manualStartRequired: Boolean, trigger: StartTrigger): Boolean =
        manualStartRequired && trigger != StartTrigger.BUTTON

    /**
     * 返回下一次恢复计划；没有计划时返回 null。
     *
     * @param retriesUsed 当前用户连接请求已经消耗的恢复次数，不含本次。
     * @param replugRequired true 表示 carInfo 已经成功发出，必须经过 ReplugGate。
     */
    fun next(
        cause: EndCause,
        retriesUsed: Int,
        replugRequired: Boolean,
        phonePresent: Boolean,
        gateOpen: Boolean,
        connectionWanted: Boolean,
        config: WiredRecoveryConfig,
        cleanupComplete: Boolean = true,
    ): WiredRecoveryPlan? {
        if (!cleanupComplete || !config.enabled || !connectionWanted || !phonePresent || !gateOpen || replugRequired) return null
        if (retriesUsed < 0 || retriesUsed >= config.boundedMaxRetries) return null
        if (!isTransient(cause)) return null

        val retryNumber = retriesUsed + 1
        val delay = config.backoffMillis.getOrNull(retriesUsed)
            ?.takeIf { it >= 0L }
            ?: WiredRecoveryConfig.DEFAULT_BACKOFF_MILLIS.last()
        return WiredRecoveryPlan(retryNumber, delay)
    }

    /** 可用于诊断日志的安全原因标签；不包含 detail/message/token。 */
    fun reasonTag(cause: EndCause): String = when (cause) {
        EndCause.UserStop -> "user_stop"
        is EndCause.Wired -> "wired_${cause.reason.name.lowercase()}"
        is EndCause.Session -> when (cause.reason) {
            EndReason.LocalStop -> "session_local_stop"
            EndReason.ControlHandshakeTimeout -> "session_handshake_timeout"
            is EndReason.AuthFailed -> "session_auth_failed"
            is EndReason.ProtocolError -> "session_protocol_error"
            is EndReason.PeerClosed -> "session_peer_closed"
            is EndReason.NetworkError -> "session_network_error"
            is EndReason.KeepAliveTimeout -> "session_keepalive_timeout"
            is EndReason.ProjectionEnded -> "session_projection_ended"
            is EndReason.VideoSinkFailed -> "session_video_sink_failed"
            is EndReason.InternalError -> "session_internal_error"
        }
        is EndCause.Failure -> "controller_failure"
    }

    /** 瞬时故障白名单；默认不把未知/需用户动作的原因纳入自动恢复。 */
    fun isTransient(cause: EndCause): Boolean = when (cause) {
        EndCause.UserStop -> false
        is EndCause.Failure -> true
        is EndCause.Wired -> cause.reason in TRANSIENT_WIRED_REASONS
        is EndCause.Session -> when (cause.reason) {
            EndReason.ControlHandshakeTimeout,
            is EndReason.PeerClosed,
            is EndReason.NetworkError,
            is EndReason.KeepAliveTimeout,
            is EndReason.ProtocolError,
            is EndReason.VideoSinkFailed,
            is EndReason.InternalError,
            -> true
            // 认证失败（包括 NotTrusted/用户拒绝）和投屏层主动结束不能靠重试修复。
            EndReason.LocalStop,
            is EndReason.AuthFailed,
            is EndReason.ProjectionEnded,
            -> false
        }
    }

    private val TRANSIENT_WIRED_REASONS = setOf(
        WiredEndReason.CAR_INFO_FAILED,
        WiredEndReason.USB_NETWORK_UNUSABLE,
        WiredEndReason.LINK_LOST,
        WiredEndReason.TUNNEL_CLOSED,
        WiredEndReason.ERROR,
    )
}
