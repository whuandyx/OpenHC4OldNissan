package io.github.gcbond.openhc.diagnostics

/** Observation only. First attach during an active trigger is never treated as a new edge. */
internal class ReverseShadow(initial: Boolean?) {
    private var active = initial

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
        fun decide(raw: Int?, elapsedMs: Long) = when {
            raw == null || raw !in 0..250 || elapsedMs !in 0..500 -> "allow_unknown"
            raw > 20 -> "would_block"
            else -> "would_allow"
        }
    }
}
