package io.github.gcbond.openhc.platform.media

import org.junit.Test
import kotlin.test.*

class PcmContinuityTest {
    @Test fun avoidPaddingWhileMoreThanTwoPollsRemain() {
        val flow = PcmContinuity(48000, 3840)
        assertEquals(0, flow.silenceNeeded(961))
        assertEquals(480, flow.silenceNeeded(960))
    }
    @Test fun prefillNeverBlocksOnMoreThanHalfATrackAndPreservesEveryFrame() {
        val flow = PcmContinuity(48000, 3840)
        var playing = false
        var pausedWrites = 0
        var allWrites = 0
        repeat(30) {
            var chunk = 256
            if (!playing) {
                val prefix = flow.prefillNeeded(chunk)
                pausedWrites += prefix
                allWrites += prefix
                flow.primed(prefix)
                chunk -= prefix
                assertTrue(pausedWrites <= 1920)
                if (flow.ready) playing = true
            }
            if (playing) allWrites += chunk
        }
        assertTrue(playing)
        assertEquals(1920, pausedWrites)
        assertEquals(30 * 256, allWrites)
    }

    @Test fun shortGapKeepsPlayingAndDoesNotSpendAnotherRecoveryBudgetOnRealAudio() {
        val flow = PcmContinuity(48000, 3840)
        assertEquals(0, flow.silenceNeeded(4800))
        repeat(12) {
            val count = flow.silenceNeeded(960)
            assertEquals(480, count)
            flow.padded(count)
            assertFalse(flow.shouldPause(0))
        }
        assertEquals(5760, flow.realData())
        assertEquals(0, flow.silenceFrames)
        assertFalse(flow.shouldPause(0))
    }

    @Test fun prolongedSilenceIsBoundedAtDifferentRatesAndPauseRequiresDraining() {
        for (rate in listOf(8000, 44100, 48000)) {
            val flow = PcmContinuity(rate, rate / 10)
            repeat(100) { flow.padded(flow.silenceNeeded(0)) }
            assertEquals(rate / 5, flow.silenceFrames)
            assertEquals(0, flow.silenceNeeded(0))
            assertFalse(flow.shouldPause(rate.toLong() / 20))
            assertTrue(flow.shouldPause(0))
            flow.primed(flow.prefillFrames)
            flow.paused()
            assertFalse(flow.ready)
            flow.realData()
            assertEquals(0, flow.silenceFrames)
        }
    }

    @Test fun atomicStarvationDoesNotPauseAlreadyArrivedDataOrDoubleCount() {
        val queue = AudioJitterQueue(10, 20, 40)
        queue.offer(ByteArray(40), 10)
        queue.take(0)
        queue.offer(ByteArray(4), 1) // 先前判空后生产者送来的数据。
        assertFalse(queue.tryStarveIfStillEmpty())
        queue.take(0)
        assertTrue(queue.tryStarveIfStillEmpty())
        assertFalse(queue.tryStarveIfStillEmpty())
        assertEquals(1, queue.starvations)
        queue.offer(ByteArray(40), 10)
        assertNotNull(queue.take(0))
    }

    @Test fun missingDataFadesToZeroThenNewDataFadesInWithoutChangingItsLength() {
        val smoother = PcmTransitionSmoother(1000, 2, 5)
        val old = pcm(10000, -10000)
        smoother.process(old, 0, old.size)
        val silence = ByteArray(40)
        smoother.silence(silence)
        assertContentEquals(pcm(8000, -8000, 6000, -6000, 4000, -4000, 2000, -2000,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), silence)
        smoother.silence(silence)
        assertTrue(silence.all { it == 0.toByte() })
        smoother.reset()
        val next = pcm(10000, -10000)
        smoother.process(next, 0, next.size)
        assertContentEquals(pcm(2000, -2000), next)
    }

    private fun pcm(vararg samples: Int): ByteArray = ByteArray(samples.size * 2).also { bytes ->
        samples.forEachIndexed { index, sample ->
            bytes[index * 2] = sample.toByte()
            bytes[index * 2 + 1] = (sample shr 8).toByte()
        }
    }
}
