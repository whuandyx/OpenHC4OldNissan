package io.github.gcbond.openhc.diagnostics

/** Observation only. First attach during an active trigger is never treated as a new edge. */
internal class ReverseShadow(initial: Boolean?) {
    private var active = initial

    fun attach(snapshot: Boolean?, read: () -> String): String {
        active = snapshot
        return when (snapshot) {
            true -> "decision=keep_visible " + read()
            false -> "idle"
            null -> "decision=allow_unknown"
        }
    }

    // Events arriving during registration cannot establish a fresh rising edge.
    fun callback(on: Boolean, ready: Boolean, read: () -> String): String {
        if (!ready) {
            active = null
            return "registration_race decision=allow_unknown"
        }
        return event(on, read)
    }

    fun event(on: Boolean, read: () -> String): String {
        val previous = active
        active = on
        return when {
            !on -> "off"
            previous == true -> "repeat"
            previous == null -> "decision=allow_unknown"
            else -> read()
        }
    }

    companion object {
        fun threshold(value: Int) = value.coerceIn(20, 250)
        fun simulate(raw: Int?, elapsedMs: Long, limit: Int = 20) = when {
            raw == null || raw !in 0..250 || elapsedMs !in 0..500 -> "allow_unknown"
            raw > threshold(limit) -> "would_block"
            else -> "would_allow"
        }

        // Source time must refer to this sample in the same monotonic clock domain.
        // Never substitute Binder completion time, a changed value or a polling timestamp.
        fun evaluate(raw: Int?, status: String, trigger: Long, now: Long,
                     sourceMs: Long?, limit: Int): String {
            val reason = when {
                trigger < 0 || now < trigger -> "clock_invalid"
                now - trigger > 500 || status == "timeout" -> "timeout"
                status != "ok" -> "read_failed"
                raw == null || raw !in 0..250 -> "invalid_speed"
                sourceMs == null -> "source_unknown"
                sourceMs < 0 || sourceMs > trigger -> "source_invalid"
                now - sourceMs > 500 -> "source_stale"
                else -> null
            }
            val age = if (sourceMs != null && sourceMs >= 0 && sourceMs <= now) (now - sourceMs).toString() else "unknown"
            val decision = if (reason == null) simulate(raw, now - trigger, limit) else "allow_unknown"
            return "mcu_age_ms=$age decision=$decision reason=${reason ?: "fresh"}"
        }
    }
}
