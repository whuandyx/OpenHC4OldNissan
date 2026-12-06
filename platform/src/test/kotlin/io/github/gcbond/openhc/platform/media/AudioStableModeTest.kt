package io.github.gcbond.openhc.platform.media

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertContentEquals

class AudioStableModeTest {
    @Test fun stableParametersConvertAtActualPhoneSampleRates() {
        val tuning = AudioPlaybackMode.STABLE.tuning()
        for (rate in listOf(8000, 44100, 48000)) {
            assertEquals(rate * 120 / 1000, tuning.startFrames(rate))
            assertEquals(rate * 160 / 1000, tuning.targetFrames(rate))
            assertEquals(rate * 400 / 1000, tuning.maxFrames(rate))
            assertEquals(rate * 80 / 1000 * 4, tuning.trackBytes(rate, 4, 1))
        }
        assertEquals(100000, tuning.trackBytes(48000, 4, 100000))
    }

    @Test fun stableDoesNotTrimStartupBurstBelowHardLimit() {
        val tuning = AudioPlaybackMode.STABLE.tuning()
        val queue = AudioJitterQueue(tuning.startFrames(1000), tuning.targetFrames(1000), tuning.maxFrames(1000), startWindowMillis = tuning.startWindowMillis.toLong())
        repeat(30) { queue.offer(ByteArray(20), 10) }
        assertEquals(0, queue.take(0)!!.data.size - 20)
        assertEquals(0L, queue.startTrimmedFrames)
        assertEquals(290L, queue.bufferedFrames)
    }

    @Test fun zeroWriteLimitAllowsProgressOnLastAttempt() {
        var calls = 0
        val recovered = PcmWriteLoop.write(8, 4, { false }, { _, _ -> if (++calls < 200) 0 else 8 }, {}, { 0L })
        assertEquals(200, calls)
        assertEquals(PcmWriteLoop.Result(8), recovered)
        calls = 0
        val stalled = PcmWriteLoop.write(8, 4, { false }, { _, _ -> calls++; 0 }, {}, { 0L })
        assertEquals(200, calls)
        assertTrue(stalled.failure != null)
    }

    @Test fun classicPreservesDefaultsAndStableSurvivesCushion() {
        val classic = AudioPlaybackMode.parse("unknown").tuning()
        assertEquals(listOf(80, 100, 300, 40, 0), listOf(classic.startMillis, classic.targetMillis, classic.maxMillis, classic.trackMillis, classic.transitionMillis))
        assertEquals(AudioPlaybackMode.CLASSIC, AudioPlaybackMode.parse(null))
        val stable = AudioPlaybackMode.STABLE.tuning(extraDelayMillis = 50, mediaStream = 3).withCushion(100)
        assertEquals(AudioPlaybackMode.STABLE, stable.playbackMode)
        assertEquals(5, stable.transitionMillis)
        assertEquals(270, stable.startFrames(1000))
        assertEquals(310, stable.targetFrames(1000))
        assertEquals(550, stable.maxFrames(1000))
        assertEquals(3, stable.mediaStream)
        assertEquals(0, stable.startWindowMillis)
    }

    @Test fun startupRampSpansBlocksAndLeavesSteadyAudioUntouched() {
        val smoother = PcmTransitionSmoother(1000, 1, 5)
        smoother.reset()
        val first = pcm(10000, 10000)
        smoother.process(first, 0, first.size)
        assertContentEquals(pcm(2000, 4000), first)
        val second = pcm(10000, 10000, 10000, 10000)
        smoother.process(second, 0, second.size)
        assertContentEquals(pcm(6000, 8000, 10000, 10000), second)
        val steady = pcm(-32768, 32767, -1, 0)
        val expected = steady.copyOf()
        smoother.process(steady, 0, steady.size)
        assertContentEquals(expected, steady)
    }

    @Test fun discontinuityBridgesEachChannelWithoutChangingLengthOrOutsideRange() {
        val smoother = PcmTransitionSmoother(1000, 2, 2)
        val old = pcm(10000, -10000)
        smoother.process(old, 0, old.size)
        smoother.bridge()
        val next = pcm(123, -10000, 10000, -10000, 10000, 456)
        smoother.process(next, 2, 8)
        assertContentEquals(pcm(123, 0, 0, -10000, 10000, 456), next)
        smoother.reset()
        val restarted = pcm(10000, -10000)
        smoother.process(restarted, 0, restarted.size)
        assertContentEquals(pcm(5000, -5000), restarted)
    }

    @Test fun shortAndZeroWritesRetryRemainingBytes() {
        val replies = ArrayDeque(listOf(4, 0, 4, 8))
        val offsets = mutableListOf<Int>()
        var clock = 0L
        val result = PcmWriteLoop.write(16, 4, { false }, { offset, _ -> offsets += offset; replies.removeFirst() }, { clock += 5 }, { clock })
        assertEquals(listOf(0, 4, 4, 8), offsets)
        assertEquals(PcmWriteLoop.Result(16), result)
    }

    @Test fun persistentZeroWritesAreBoundedAndCloseCancelsRetry() {
        var clock = 0L
        var calls = 0
        val stalled = PcmWriteLoop.write(8, 4, { false }, { _, _ -> calls++; 0 }, { clock += 5 }, { clock })
        assertTrue(calls <= 200)
        assertEquals(0, stalled.bytes)
        assertTrue(stalled.failure != null)
        var closed = false
        val cancelled = PcmWriteLoop.write(8, 4, { closed }, { _, _ -> 0 }, { closed = true }, { 0L })
        assertEquals(PcmWriteLoop.Result(0), cancelled)
    }

    @Test fun writeFailurePreservesProgressAndRejectsUnalignedLength() {
        var first = true
        val result = PcmWriteLoop.write(8, 4, { false }, { _, _ -> if (first) { first = false; 4 } else -6 }, {}, { 0L })
        assertEquals(4, result.bytes)
        assertTrue(result.failure!!.contains("-6"))
        val bad = PcmWriteLoop.write(8, 4, { false }, { _, _ -> 3 }, {}, { 0L })
        assertTrue(bad.failure != null)
    }

    @Test fun queueMarksOverflowAndTrimAtTheCorrectBoundary() {
        val queue = AudioJitterQueue(2, 4, 6, startWindowMillis = 0)
        repeat(4) { queue.offer(pcm(it, it), 2) }
        assertTrue(queue.take(0)!!.discontinuity)
        assertEquals(false, queue.take(0)!!.discontinuity)
        val trimming = AudioJitterQueue(2, 2, 20, trimHoldMillis = 0, trimSpacingMillis = 0, trimStepFrames = 2)
        repeat(4) { trimming.offer(pcm(it, it), 2) }
        assertEquals(false, trimming.take(0)!!.discontinuity)
        assertTrue(trimming.take(0)!!.discontinuity)
    }

    private fun pcm(vararg samples: Int): ByteArray = ByteArray(samples.size * 2).also { data ->
        samples.forEachIndexed { index, value -> data[index * 2] = value.toByte(); data[index * 2 + 1] = (value shr 8).toByte() }
    }
}
