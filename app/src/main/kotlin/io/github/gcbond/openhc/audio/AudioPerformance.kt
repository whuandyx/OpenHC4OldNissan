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
