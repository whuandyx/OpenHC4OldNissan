package io.github.gcbond.openhc.platform.bluetooth

/** FE35 only. Never dump credentials, payloads, or valid Nearby frames. All calls on the ANW queue. */
internal class AnwHandshakeTrace {
    private var start = -1L
    private var seen = false

    fun beforeWrite(time: Long) {
        if (start < 0) start = time
    }

    fun first(bytes: ByteArray, length: Int, arrived: Long, delivered: Long): String? {
        if (seen || length !in 1..bytes.size) return null
        seen = true
        val delta = if (start < 0) "before" else (arrived - start).toString()
        val head = (0 until length).firstOrNull { bytes[it] == 0x7f.toByte() } ?: -1
        val meta = "ANW_RX1 len=$length capacity=${bytes.size} fromTxMs=$delta queueMs=${delivered-arrived} nearbyAt=$head"
        if (head == 0 || length != 12) return meta
        val shape = (0 until length).map {
            when (bytes[it].toInt() and 255) {
                0 -> '0'
                127 -> 'H'
                in 1..31 -> 'C'
                in 32..126 -> 'A'
                else -> 'B'
            }
        }.joinToString("")
        val prefix = if (shape.all { it == 'A' }) "text" else (0 until 4).joinToString("") {
            (bytes[it].toInt() and 255).toString(16).padStart(2, '0')
        }
        return "$meta prefix=$prefix shape=$shape"
    }
}
