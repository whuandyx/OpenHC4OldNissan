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
        assertEquals("wall=unknown event=GEAR raw=4", VehicleEventSummary.summarize("McuReceiver 65H_gotPeripheral.GEAR: data2 = 4"))
        assertEquals("wall=unknown event=speed_volume_setting setting=2 speed_raw=39", VehicleEventSummary.summarize("AudioVolumeConverter calcReduceSpeedLevel mCurrentLevel = 2 speed 39"))
        assertEquals("wall=unknown event=speed_volume_gain level=0", VehicleEventSummary.summarize("AudioVolumeConverter ChangeSpeedVolumeIncrease  speedLevel = 0"))
        assertEquals("wall=unknown event=avm_frame raw=3", VehicleEventSummary.summarize("ReverseManager onAVMChangeDAFrameResponse: frame = 3"))
    }
}
