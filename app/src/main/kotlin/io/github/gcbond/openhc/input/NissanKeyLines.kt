package io.github.gcbond.openhc.input

/** KitKat LocalSocket 将 SO_RCVTIMEO/EAGAIN 抛为普通 IOException("Try again")。 */
internal fun isLegacySocketReadTimeout(error: java.io.IOException): Boolean =
    error is java.io.InterruptedIOException || error.message == "Try again" ||
        error.message?.contains("Resource temporarily unavailable") == true

/** 分段读取和超时不丢半行；超长/非 ASCII 行整行丢弃，避免把尾部误识别为按键。 */
internal class NissanKeyLines {
    private val line = StringBuilder()
    private var discard = false
    fun accept(bytes: ByteArray, count: Int): List<String> {
        require(count in 0..bytes.size)
        val result = ArrayList<String>()
        for (index in 0 until count) {
            val value = bytes[index].toInt() and 255
            if (value == 10) {
                if (!discard) result += line.toString().trimEnd('\r')
                line.setLength(0)
                discard = false
            } else if (!discard) {
                if (value > 127 || line.length >= 128) { discard = true; line.setLength(0) }
                else line.append(value.toChar())
            }
        }
        return result
    }
}
