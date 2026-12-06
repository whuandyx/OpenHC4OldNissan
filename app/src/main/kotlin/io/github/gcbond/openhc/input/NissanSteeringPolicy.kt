package io.github.gcbond.openhc.input

import io.github.gcbond.openhc.platform.media.MediaKeyForwarder

/** NTDA3 原厂映射：W_SEEK_UP(26)=上一首，W_SEEK_DOWN(27)=下一首。 */
internal class NissanSteeringPolicy {
    private val pressed = HashSet<Int>()

    fun onKey(code: Int, action: Int): MediaKeyForwarder.Command? {
        val command = when (code) {
            26 -> MediaKeyForwarder.Command.PREVIOUS
            27 -> MediaKeyForwarder.Command.NEXT
            else -> return null
        }
        return when (action) {
            4 -> { pressed.add(code); null } // SHORT_DOWN
            3 -> null // LONG_DOWN（可能重复），松开时只切一首
            1, 2 -> if (pressed.remove(code)) command else null // SHORT_UP / LONG_UP
            else -> null
        }
    }
}
