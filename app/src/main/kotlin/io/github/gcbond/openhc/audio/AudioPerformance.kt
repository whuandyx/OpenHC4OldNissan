package io.github.gcbond.openhc.audio

import io.github.gcbond.openhc.platform.media.AudioLatency

data class AudioLanePerformance(
    val usage: String,
    val mode: String,
    val queuedMillis: Long,
    val latency: AudioLatency?,
    val starvations: Int,
    val droppedMillis: Long,
    val trimmedMillis: Long,
    val underruns: Int?,
    val format: String,
    val packets: Long,
    /** 已接受进播放器队列的输入帧（AAC 按每帧 1024 个采样计）。 */
    val inputFrames: Long = 0,
    /** 距最近一次接受输入帧的时间；尚未收到输入时为 null。 */
    val inputAgeMillis: Long? = null,
    /** 已从队列写入 AudioTrack 的帧；不等于车机已经听到。 */
    val writtenFrames: Long = 0,
    /** AudioTrack 播放头最近一次由播放器线程观察到的帧位置。 */
    val playedFrames: Long = 0,
    /** 距最近一次写入或播放头前进的时间；尚未有输出时为 null。 */
    val progressAgeMillis: Long? = null,
    /** 最近一次本地播放器错误；不包含音频内容或身份信息。 */
    val lastError: String? = null,
    /** 解码/输入 PCM（可选 smoother 前）的绝对值峰值，不代表扬声器实际输出。 */
    val pcmPeak: Int? = null,
    /** 16 位 PCM 输入中恰好达到满幅的样本数。 */
    val clippedSamples: Long = 0,
    /** 距最近一次 AudioTrack.write 写入正数帧。 */
    val writeAgeMillis: Long? = null,
    /** 距最近一次观察到 AudioTrack 播放头前进。 */
    val playbackHeadAgeMillis: Long? = null,
)

data class AudioPerformance(
    val attempt: Int,
    val sampledAtMillis: Long,
    val active: Boolean,
    val lanes: List<AudioLanePerformance>,
    val failures: Int,
)

/** 有限大小的内存快照；旧会话迟到的回调不能覆盖新会话。不会另开采集线程。 */
object AudioPerformanceStore {
    @Volatile var observing: Boolean = false
    private var generation = 0L
    @Volatile var latest: AudioPerformance? = null
        private set

    @Synchronized fun begin(attempt: Int): Long {
        generation++
        latest = AudioPerformance(attempt, 0, true, emptyList(), 0)
        return generation
    }

    @Synchronized fun publish(token: Long, snapshot: AudioPerformance) {
        if (token == generation) latest = snapshot
    }

    @Synchronized fun end(token: Long) {
        if (token == generation) latest = latest?.copy(active = false)
    }
}
