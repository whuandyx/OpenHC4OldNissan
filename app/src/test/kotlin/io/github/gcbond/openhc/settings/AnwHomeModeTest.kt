package io.github.gcbond.openhc.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class AnwHomeModeTest {
    private fun mode(trial: Boolean = false, build: String = "nissanRelease", sdk: Int = 19,
                     display: String = "NTDA3_P350", manufacturer: String = "HSAE") =
        AnwHomeMode.resolve(build, trial, sdk, display, manufacturer)

    @Test fun nissanKeepsUsbAndAddsScan() = assertEquals(AnwHomeMode.BOTH, mode())
    @Test fun separateTrialIsScanOnly() = assertEquals(AnwHomeMode.SCAN, mode(trial = true))
    @Test fun otherBuildsAndDevicesStayWired() {
        for (actual in listOf(mode(build = "release"), mode(sdk = 20), mode(display = "NTDA3"),
            mode(manufacturer = "other"), mode(trial = true, sdk = 18))) {
            assertEquals(AnwHomeMode.WIRED, actual)
        }
    }
}
