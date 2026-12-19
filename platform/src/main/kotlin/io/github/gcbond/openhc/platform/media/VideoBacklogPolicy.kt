package io.github.gcbond.openhc.platform.media

/**
 * 送进解码线程前的积压处理档位。
 *
 * [CLASSIC] 是旧行为：只按 [VideoDecoder.Options.maxQueuedFrames] 限制帧数。
 * 另外两档仍然有界，但分别把积压的帧数、年龄和字节数限制在适合该档位的范围内。
 */
enum class VideoBacklogMode(val key: String) {
    CLASSIC("classic"),
    LOW_LATENCY("low_latency"),
    SMOOTH("smooth");

    companion object {
        /** 未知值和旧版本没有保存过的值都回到不改变行为的旧档。 */
        fun parse(key: String?): VideoBacklogMode = entries.firstOrNull { it.key == key } ?: CLASSIC
    }
}

/** VideoDecoder 当前尚未交给 codec 的送帧队列水位；查询不会触发排队或解码。 */
data class VideoBacklogSnapshot(
    val queuedFrames: Int,
    val queuedBytes: Long,
    /** 队首最老帧已等待的毫秒数；队列为空时为 0。 */
    val oldestWaitMs: Long,
)

/**
 * 送帧队列溢出后的重同步标记。调用方须在 queueLock 内使用：标记只会绑定到
 * 溢出后真正被保留下来的下一帧，已经出队的旧帧不会误消费未来的丢帧事件。
 */
internal class VideoBacklogGap {
    private var pending = false

    fun markOverflow() {
        pending = true
    }

    /** 显式断档也会清掉 pending，避免同一个事件留给后续帧再次触发。 */
    fun bind(explicitAfterGap: Boolean): Boolean {
        val wasPending = pending
        pending = false
        return explicitAfterGap || wasPending
    }

    fun clear() {
        pending = false
    }
}

/**
 * 纯逻辑的送帧队列上限。VideoDecoder 只用 [wouldOverflow] 决定是否整队作废，
 * 所以丢帧后一定会沿用已有的等待关键帧恢复路径，不会在参考链断开后继续送 P 帧。
 *
 * [configuredMaxFrames] 是旧版 `maxQueuedFrames` 的值，CLASSIC 原样使用。两档新策略有
 * 各自固定的帧数硬上限，避免配置值意外让低延迟／流畅策略失去预期边界。
 */
class VideoBacklogPolicy(
    val mode: VideoBacklogMode,
    configuredMaxFrames: Int,
) {
    init {
        require(configuredMaxFrames > 0) { "送帧队列上限必须是正数" }
    }

    /** 送帧队列允许保留的最大访问单元数（达到上限仍可入队，下一个才触发整队作废）。 */
    val maxFrames: Int = when (mode) {
        VideoBacklogMode.CLASSIC -> configuredMaxFrames
        VideoBacklogMode.LOW_LATENCY -> LOW_LATENCY_MAX_FRAMES
        VideoBacklogMode.SMOOTH -> SMOOTH_MAX_FRAMES
    }

    /** 队首最老帧允许等待的时间；CLASSIC 不增加时间上限。 */
    val maxAgeMs: Long? = when (mode) {
        VideoBacklogMode.CLASSIC -> null
        VideoBacklogMode.LOW_LATENCY -> LOW_LATENCY_MAX_AGE_MS
        VideoBacklogMode.SMOOTH -> SMOOTH_MAX_AGE_MS
    }

    /** 队列压缩数据允许占用的字节数；CLASSIC 不增加字节上限。 */
    val maxBytes: Long? = when (mode) {
        VideoBacklogMode.CLASSIC -> null
        VideoBacklogMode.LOW_LATENCY -> LOW_LATENCY_MAX_BYTES
        VideoBacklogMode.SMOOTH -> SMOOTH_MAX_BYTES
    }

    /**
     * 判断再接收一个 [incomingBytes] 字节的访问单元是否要作废整队。
     *
     * [queuedFrames] 和 [queuedBytes] 是当前队列值，[oldestAgeMs] 是队首帧年龄；队列为空时
     * 传负数。边界采用「达到时间上限即丢」「超过帧数／字节上限才丢」：这样队列可以精确
     * 使用到配置的上限，同时不会保留已经超时的旧帧。
     */
    fun wouldOverflow(
        queuedFrames: Int,
        queuedBytes: Long,
        oldestAgeMs: Long,
        incomingBytes: Int,
        streamAgeMs: Long = -1,
    ): Boolean {
        require(queuedFrames >= 0) { "队列帧数不能为负数" }
        require(queuedBytes >= 0) { "队列字节数不能为负数" }
        require(incomingBytes >= 0) { "新帧字节数不能为负数" }
        // During codec startup only, allow a brief burst for the standard eight-frame queue.
        if (queuedFrames >= maxFrames) {
            return !(mode == VideoBacklogMode.CLASSIC && maxFrames == 8 &&
                streamAgeMs in 0L until 3000L && oldestAgeMs in 0L until 350L &&
                queuedFrames < SMOOTH_MAX_FRAMES && queuedBytes <= SMOOTH_MAX_BYTES - incomingBytes)
        }

        val maxAge = maxAgeMs
        if (maxAge != null && queuedFrames > 0 && oldestAgeMs >= maxAge) return true

        val maxBytes = maxBytes
        if (maxBytes != null) {
            val incoming = incomingBytes.toLong()
            if (incoming > maxBytes || queuedBytes > maxBytes - incoming) return true
        }
        return false
    }

    companion object {
        /** 低延迟档最多保留约 4 帧，通常对应一帧以上的传输／解码抖动余量。 */
        const val LOW_LATENCY_MAX_FRAMES = 4
        const val LOW_LATENCY_MAX_AGE_MS = 150L
        const val LOW_LATENCY_MAX_BYTES = 2L * 1024 * 1024

        /** 流畅档保留约 12 帧，给短时解码抖动留余量。 */
        const val SMOOTH_MAX_FRAMES = 12
        const val SMOOTH_MAX_AGE_MS = 500L
        const val SMOOTH_MAX_BYTES = 6L * 1024 * 1024
    }
}
