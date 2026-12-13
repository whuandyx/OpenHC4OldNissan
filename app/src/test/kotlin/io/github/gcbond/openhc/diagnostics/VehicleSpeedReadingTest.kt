package io.github.gcbond.openhc.diagnostics

import kotlin.test.*

class VehicleSpeedReadingTest {
    @Test fun rawValueRemainsUncalibratedAndBecomesExplicitlyStale() {
        val reading = VehicleSpeedReading.from(mapOf("speed_status" to "ok", "speed_raw" to "38"), 1_000)
        assertContains(reading.display(2_000), "原始值：38")
        assertContains(reading.display(2_000), "非已确认 km/h")
        assertContains(reading.display(2_000), "源更新时间未知")
        assertContains(reading.display(5_000), "数据已过期")
    }

    @Test fun deniedOrMalformedReadNeverDisplaysZeroOrPreviousSuccess() {
        val denied = VehicleSpeedReading.from(mapOf("speed_status" to "permission_denied", "speed_raw" to "0"), 1_000)
        assertContains(denied.display(1_000), "原始值：不可用")
        assertContains(denied.display(1_000), "读取被拒绝")
        assertNull(VehicleSpeedReading.from(mapOf("speed_status" to "ok", "speed_raw" to "unknown"), 1_000).raw)
    }
}
