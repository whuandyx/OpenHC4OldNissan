package io.github.gcbond.openhc.platform.media

/** 在起播或丢块后的边界做短线性过渡，不插入或删除采样帧；仅处理播放器自己持有的 PCM。 */
internal class PcmTransitionSmoother(sampleRate: Int, private val channels: Int, millis: Int) {
    private val frames = AudioTuning.framesFor(sampleRate, millis)
    private val previous = IntArray(channels)
    private val anchor = IntArray(channels)
    private var position = frames

    init { require(sampleRate > 0 && channels in 1..2 && millis in 1..20) }

    fun reset() {
        previous.fill(0)
        bridge()
    }

    fun bridge() {
        previous.copyInto(anchor)
        position = 0
    }

    /** 从最近提交的采样淡出到零；后续短静音块保持零。输出仍是原来的帧数。 */
    fun silence(data: ByteArray) {
        require(data.size % (channels * 2) == 0)
        data.fill(0)
        val count = minOf(data.size / (channels * 2), frames)
        for (frame in 0 until count) for (channel in 0 until channels) {
            val value = (previous[channel].toLong() * (frames - frame - 1) / frames).toInt()
            val at = (frame * channels + channel) * 2
            data[at] = value.toByte()
            data[at + 1] = (value shr 8).toByte()
        }
        previous.fill(0)
        anchor.fill(0)
        position = frames
    }

    fun process(data: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= data.size - length)
        val frameBytes = channels * 2
        require(length % frameBytes == 0)
        if (length == 0) return
        var at = offset
        val end = offset + length
        while (position < frames && at < end) {
            position++
            for (channel in 0 until channels) {
                val index = at + channel * 2
                val input = sample(data, index)
                val output = ((anchor[channel].toLong() * (frames - position) + input.toLong() * position) / frames).toInt()
                data[index] = output.toByte()
                data[index + 1] = (output shr 8).toByte()
            }
            at += frameBytes
        }
        for (channel in 0 until channels) previous[channel] = sample(data, end - frameBytes + channel * 2)
    }

    private fun sample(data: ByteArray, index: Int): Int =
        ((data[index].toInt() and 255) or (data[index + 1].toInt() shl 8)).toShort().toInt()
}
