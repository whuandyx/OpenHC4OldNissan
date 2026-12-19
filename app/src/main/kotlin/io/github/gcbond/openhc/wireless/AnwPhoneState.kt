package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.platform.bluetooth.AnwPeer

/** Only a verified HFP query can change the displayed peer. Broadcast data is a hint. */
internal data class AnwPhoneState(val phase: Phase, val suffix: String = "", val known: Boolean = false) {
    enum class Phase { CHECKING, UNAVAILABLE, DISCONNECTED, CONNECTED }

    companion object {
        fun fromQuery(address: String?, knownPhones: Set<String>): AnwPhoneState {
            if (address == null) return AnwPhoneState(Phase.DISCONNECTED)
            val phone = AnwPeer.normalize(address) ?: return AnwPhoneState(Phase.UNAVAILABLE)
            return AnwPhoneState(Phase.CONNECTED, phone.takeLast(5), knownPhones.any { AnwPeer.normalize(it) == phone })
        }
    }
}

internal enum class AnwTrigger {
    STARTUP, FOREGROUND, WAKE, HFP_UP, HFP_DOWN;

    // 启动查询不依赖广播，直接投递到工作线程。其余触发保留原厂状态收敛时间。
    val initialDelayMillis: Long get() = if (this == STARTUP) 0L else 250L

    fun retryDelay(phase: AnwPhoneState.Phase, attempt: Int): Long? {
        val pending = when (phase) {
            AnwPhoneState.Phase.UNAVAILABLE -> true
            AnwPhoneState.Phase.DISCONNECTED -> this == HFP_UP || this == STARTUP || this == WAKE
            AnwPhoneState.Phase.CONNECTED -> this == HFP_DOWN
            AnwPhoneState.Phase.CHECKING -> false
        }
        return if (pending) listOf(800L, 2500L, 6000L).getOrNull(attempt) else null
    }

    companion object {
        fun hfp(profile: Int, value: Int, lost: Boolean): AnwTrigger? = when {
            profile != 0 -> null
            lost || value == 0 -> HFP_DOWN
            value == 1 -> HFP_UP
            else -> null
        }
    }
}
