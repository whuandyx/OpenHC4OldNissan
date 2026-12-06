package io.github.gcbond.openhc.ui

import org.junit.Test
import kotlin.test.assertEquals

class ProcessLoadMeterTest {
    @Test fun firstSampleAndInvalidIntervalsAreUnknown() {
        val meter = ProcessLoadMeter()
        assertEquals(null, meter.sample(1000, 100))
        assertEquals(null, meter.sample(1000, 110))
        assertEquals(null, meter.sample(2000, 50))
        assertEquals(25.0, meter.sample(3000, 300))
    }
    @Test fun processCanUseMoreThanOneCore() {
        val meter = ProcessLoadMeter()
        meter.sample(1000, 0)
        assertEquals(150.0, meter.sample(2000, 1500))
    }
}
