package io.github.gcbond.openhc.platform.media

/** 每路独立。到包与报告由 AudioOutput 的锁串行化，播放线程只更新两个极值。 */
internal class AudioTimingWindow {
    private val gaps = IntArray(1002)
    private var previous = -1L
    private var count = 0
    private var longest = 0L
    private var low = Long.MAX_VALUE
    private var slowest = 0L

    fun arrival(now: Long) {
        if (previous >= 0) {
            val gap = (now - previous).coerceAtLeast(0)
            gaps[gap.coerceAtMost(1001).toInt()]++
            count++
            longest = maxOf(longest, gap)
        }
        previous = now
    }

    @Synchronized fun observeQueue(ms: Long) {
        low = minOf(low, ms)
    }

    @Synchronized fun processed(ms: Long) {
        slowest = maxOf(slowest, ms)
    }

    private fun percentile(percent: Int): String {
        if (count == 0) return "na"
        var remaining = (count * percent + 99) / 100
        for (i in gaps.indices) {
            remaining -= gaps[i]
            if (remaining <= 0) return if (i == 1001) ">1000" else i.toString()
        }
        return "na"
    }

    fun report(): String {
        val arrivals = " gap_n=$count gap_p95_ms=${percentile(95)} gap_p99_ms=${percentile(99)} gap_max_ms=$longest"
        gaps.fill(0)
        longest = 0
        count = 0
        val minQueue: Long
        val maxProcess: Long
        synchronized(this) {
            minQueue = low
            maxProcess = slowest
            low = Long.MAX_VALUE
            slowest = 0
        }
        return arrivals + " queue_min_ms=${if (minQueue == Long.MAX_VALUE) "na" else minQueue} process_max_ms=$maxProcess"
    }
}
