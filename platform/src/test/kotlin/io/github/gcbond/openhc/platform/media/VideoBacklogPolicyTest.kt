package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 视频送帧队列积压档位的纯逻辑边界。 */
class VideoBacklogPolicyTest {

    @Test
    fun modeKeysRoundTripAndUnknownFallsBackToClassic() {
        assertEquals("classic", VideoBacklogMode.CLASSIC.key)
        assertEquals("low_latency", VideoBacklogMode.LOW_LATENCY.key)
        assertEquals("smooth", VideoBacklogMode.SMOOTH.key)
        assertEquals(VideoBacklogMode.LOW_LATENCY, VideoBacklogMode.parse("low_latency"))
        assertEquals(VideoBacklogMode.SMOOTH, VideoBacklogMode.parse("smooth"))
        assertEquals(VideoBacklogMode.CLASSIC, VideoBacklogMode.parse(null))
        assertEquals(VideoBacklogMode.CLASSIC, VideoBacklogMode.parse("unknown"))
    }

    @Test
    fun classicKeepsTheLegacyConfiguredFrameBoundary() {
        val policy = VideoBacklogPolicy(VideoBacklogMode.CLASSIC, configuredMaxFrames = 8)
        assertEquals(8, policy.maxFrames)
        assertEquals(null, policy.maxAgeMs)
        assertEquals(null, policy.maxBytes)
        assertFalse(policy.wouldOverflow(7, 100_000, oldestAgeMs = 60_000, incomingBytes = 1))
        assertTrue(policy.wouldOverflow(8, 100_000, oldestAgeMs = 0, incomingBytes = 1))
    }

    @Test
    fun lowLatencyUsesFrameTimeAndByteLimitsAtTheirBoundaries() {
        val policy = VideoBacklogPolicy(VideoBacklogMode.LOW_LATENCY, configuredMaxFrames = 8)
        assertEquals(VideoBacklogPolicy.LOW_LATENCY_MAX_FRAMES, policy.maxFrames)
        assertFalse(policy.wouldOverflow(3, 100, oldestAgeMs = VideoBacklogPolicy.LOW_LATENCY_MAX_AGE_MS - 1, incomingBytes = 1))
        assertTrue(policy.wouldOverflow(3, 100, oldestAgeMs = VideoBacklogPolicy.LOW_LATENCY_MAX_AGE_MS, incomingBytes = 1))
        assertFalse(policy.wouldOverflow(3, VideoBacklogPolicy.LOW_LATENCY_MAX_BYTES - 1, oldestAgeMs = 0, incomingBytes = 1))
        assertTrue(policy.wouldOverflow(3, VideoBacklogPolicy.LOW_LATENCY_MAX_BYTES, oldestAgeMs = 0, incomingBytes = 1))
        assertTrue(policy.wouldOverflow(VideoBacklogPolicy.LOW_LATENCY_MAX_FRAMES, 0, oldestAgeMs = 0, incomingBytes = 0))
    }

    @Test
    fun smoothAllowsTwelveFramesButStillHasFiniteTimeAndByteLimits() {
        val policy = VideoBacklogPolicy(VideoBacklogMode.SMOOTH, configuredMaxFrames = 8)
        assertEquals(12, policy.maxFrames)
        assertFalse(policy.wouldOverflow(11, 100, oldestAgeMs = VideoBacklogPolicy.SMOOTH_MAX_AGE_MS - 1, incomingBytes = 1))
        assertTrue(policy.wouldOverflow(11, 100, oldestAgeMs = VideoBacklogPolicy.SMOOTH_MAX_AGE_MS, incomingBytes = 1))
        assertFalse(policy.wouldOverflow(11, VideoBacklogPolicy.SMOOTH_MAX_BYTES - 1, oldestAgeMs = 0, incomingBytes = 1))
        assertTrue(policy.wouldOverflow(11, VideoBacklogPolicy.SMOOTH_MAX_BYTES, oldestAgeMs = 0, incomingBytes = 1))
        assertTrue(policy.wouldOverflow(12, 0, oldestAgeMs = 0, incomingBytes = 0))
    }

    @Test
    fun aSingleFrameLargerThanByteLimitIsRejected() {
        val policy = VideoBacklogPolicy(VideoBacklogMode.LOW_LATENCY, configuredMaxFrames = 8)
        assertTrue(policy.wouldOverflow(0, 0, oldestAgeMs = -1, incomingBytes = policy.maxBytes!!.toInt() + 1))
    }

    @Test
    fun decoderOptionsDefaultToClassicForSourceCompatibility() {
        assertEquals(VideoBacklogMode.CLASSIC, VideoDecoder.Options().backlogMode)
    }
}
