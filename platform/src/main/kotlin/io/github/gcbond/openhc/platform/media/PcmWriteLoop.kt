package io.github.gcbond.openhc.platform.media

/** 短写保留余量；零写入有限等待，防止丢包尾或忙循环。阻塞中的系统 write 仍由系统返回。 */
internal object PcmWriteLoop {
    data class Result(val bytes: Int, val failure: String? = null)

    fun write(
        length: Int,
        frameBytes: Int,
        closed: () -> Boolean,
        output: (offset: Int, length: Int) -> Int,
        idle: () -> Unit,
        clockMillis: () -> Long,
    ): Result {
        require(length >= 0 && frameBytes > 0 && length % frameBytes == 0)
        var done = 0
        var stalledAt: Long? = null
        var zeroWrites = 0
        while (done < length && !closed()) {
            val count = output(done, length - done)
            if (count < 0) return Result(done, "AudioTrack.write 返回 $count")
            if (count > length - done || count % frameBytes != 0) return Result(done, "AudioTrack.write 返回非法长度 $count")
            if (count == 0) {
                val now = clockMillis()
                val since = stalledAt ?: now.also { stalledAt = it }
                zeroWrites++
                if (now - since >= 1_000 || zeroWrites >= 200) return Result(done, "AudioTrack.write 持续无进展，停止本路播放")
                idle()
            } else {
                done += count
                stalledAt = null
                zeroWrites = 0
            }
        }
        return Result(done)
    }
}
