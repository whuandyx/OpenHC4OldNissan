package io.github.gcbond.openhc.audio

/** Per stream. Deltas are diagnostic only, never used to discard or reorder packets. */
internal class AudioGapTrace {
    private var arrival = -1L
    private var sequence = 0
    private var timestamp = 0L
    private var source = 0L

    fun observe(now: Long, seq: Int, stamp: Long, ssrc: Long): String? {
        val gap = now - arrival
        val report = if (arrival >= 0 && source == ssrc && gap >= 250) {
            val step = (seq - sequence) and 0xffff
            val ticks = (stamp - timestamp) and 0xffffffffL
            "audio_gap_ms=$gap seq_delta=$step rtp_ticks_delta=$ticks"
        } else null
        arrival = now
        sequence = seq
        timestamp = stamp
        source = ssrc
        return report
    }
}
