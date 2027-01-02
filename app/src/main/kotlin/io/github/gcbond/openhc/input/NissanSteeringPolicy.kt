package io.github.gcbond.openhc.input

import io.github.gcbond.openhc.platform.media.MediaKeyForwarder

/** NTDA3 原厂映射：W_SEEK_UP(26)=上一首，W_SEEK_DOWN(27)=下一首。 */
internal class NissanSteeringPolicy {
    private val pressed = HashSet<Int>()
    private var heldPrevious = false

    fun onKey(code: Int, action: Int, mediaFocus: Boolean = true): MediaKeyForwarder.Command? {
        val command = when (code) {
            26 -> MediaKeyForwarder.Command.PREVIOUS
            27 -> MediaKeyForwarder.Command.NEXT
            else -> return null
        }
        return when (action) {
            4 -> {
                if (pressed.add(code) && code == 26) heldPrevious = false
                null
            }
            3 -> {
                if (code == 26 && code in pressed) heldPrevious = true
                null
            }
            1, 2 -> {
                if (!pressed.remove(code)) return null
                // 暂停后手机可能已放弃媒体焦点，仍允许同一长按恢复播放。
                if (code == 26 && (heldPrevious || action == 2)) MediaKeyForwarder.Command.PLAY_PAUSE
                else command.takeIf { mediaFocus }
            }
            else -> null
        }
    }
}
