package io.github.gcbond.openhc.ui

import io.github.gcbond.openhc.connection.RecoveryStatus
import io.github.gcbond.openhc.connection.RecoveryUiState

internal fun recoveryMessage(state: RecoveryUiState): String = when (state.status) {
    RecoveryStatus.WAITING -> "异常恢复：等待自动重试，间隔 ${state.nextDelayMs / 1000} 秒（${state.retriesUsed}/${state.maxRetries}）"
    RecoveryStatus.RETRYING -> "异常恢复：正在进行第 ${state.retriesUsed}/${state.maxRetries} 次自动重试"
    RecoveryStatus.EXHAUSTED -> "自动恢复次数已用完，请检查连接后手动点击开始"
    RecoveryStatus.IDLE -> ""
}
