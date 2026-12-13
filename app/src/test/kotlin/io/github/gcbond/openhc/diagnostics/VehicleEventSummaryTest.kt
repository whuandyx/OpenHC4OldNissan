package io.github.gcbond.openhc.diagnostics

import kotlin.test.*

class VehicleEventSummaryTest {
    @Test fun preservesNumericEvidenceAndTimeWithoutForwardingVendorPrivateText() {
        val raw = "12-12 19:44:07.920   703   865 D NTDA 180411: McuReceiver 65H_gotPeripheral.AUTO_SPEED: speedH = 0 speedL = 38 total = 38 vin=PRIVATEVIN12345 authKey=PRIVATEKEY"
        assertEquals("wall=12-12_19:44:07.920 event=AUTO_SPEED speed_raw=38", VehicleEventSummary.summarize(raw))
        assertNull(VehicleEventSummary.summarize("NTDA 180411: VIN=PRIVATEVIN12345 authKey=PRIVATEKEY"))
        assertNull(VehicleEventSummary.summarize("x".repeat(9000)))
    }

    @Test fun distinguishesSharedTriggerFromGearAndCapturesGainControl() {
        assertEquals("wall=unknown event=REVERSE raw=1", VehicleEventSummary.summarize("McuReceiver 65H_gotPeripheral.REVERSE: data2 = 1"))
        assertEquals("wall=unknown event=GEAR raw=4", VehicleEventSummary.summarize("McuReceiver 65H_gotPeripheral.GEAR: 4"))
        assertEquals("wall=unknown event=TURN_LIGHT raw=2", VehicleEventSummary.summarize("McuReceiver 65H_gotPeripheral.TURN_LIGHT: 2 vin=PRIVATE"))
        assertEquals("wall=unknown event=speed_volume_setting setting=2 speed_raw=39", VehicleEventSummary.summarize("AudioVolumeConverter calcReduceSpeedLevel mCurrentLevel = 2 speed 39"))
        assertEquals("wall=unknown event=speed_volume_gain level=0", VehicleEventSummary.summarize("AudioVolumeConverter ChangeSpeedVolumeIncrease  speedLevel = 0"))
        assertEquals("wall=unknown event=avm_frame raw=3", VehicleEventSummary.summarize("ReverseManager onAVMChangeDAFrameResponse: frame = 3"))
    }

    @Test fun signalRawValuesDoNotImplyPhysicalReverseOrTriggerSource() {
        assertEquals("wall=unknown event=GEAR raw=-1", VehicleEventSummary.summarize("McuReceiver 65H_gotPeripheral.GEAR: -1"))
        assertNull(VehicleEventSummary.summarize("McuReceiver 65H_gotPeripheral.TURN_LIGHT: unknown"))
        assertNull(VehicleEventSummary.summarize("unrelated GEAR: 2 authKey=PRIVATE"))
    }

    @Test fun followCaptureExcludesOldRingEventsAndAcceptsNewYearRollover() {
        val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
        val start = format.parse("2026-12-31 23:59:59.500")!!.time
        fun line(time: String) = "$time D NTDA: McuReceiver 65H_gotPeripheral.GEAR: 2"
        assertNull(VehicleEventSummary.summarizeSince(line("12-31 23:59:59.499"), start))
        assertNotNull(VehicleEventSummary.summarizeSince(line("12-31 23:59:59.500"), start))
        assertNotNull(VehicleEventSummary.summarizeSince(line("01-01 00:00:00.000"), start))
        assertNull(VehicleEventSummary.summarizeSince("McuReceiver 65H_gotPeripheral.GEAR: 2", start))
    }
}
