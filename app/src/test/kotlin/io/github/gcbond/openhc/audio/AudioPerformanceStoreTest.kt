package io.github.gcbond.openhc.audio

import org.junit.Test
import kotlin.test.assertEquals

class AudioPerformanceStoreTest {
    @Test fun oldSessionCannotPublishOrEndTheNewSession() {
        val old = AudioPerformanceStore.begin(1)
        val current = AudioPerformanceStore.begin(2)
        AudioPerformanceStore.publish(old, AudioPerformance(1, 500, true, emptyList(), 7))
        AudioPerformanceStore.end(old)
        assertEquals(2, AudioPerformanceStore.latest!!.attempt)
        assertEquals(true, AudioPerformanceStore.latest!!.active)
        AudioPerformanceStore.publish(current, AudioPerformance(2, 1000, true, emptyList(), 1))
        AudioPerformanceStore.end(current)
        assertEquals(false, AudioPerformanceStore.latest!!.active)
        assertEquals(1, AudioPerformanceStore.latest!!.failures)
    }
}
