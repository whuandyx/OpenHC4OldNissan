package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.core.session.WirelessEndReason
import io.github.gcbond.openhc.core.session.WirelessStep
import io.github.gcbond.openhc.platform.wifi.*
import kotlin.test.*

class AnwSubnetTest {
    private val timeout = WirelessEndReason.Failed(WirelessStep.PHONE_JOIN, "timeout", phoneJoinTimeout = true)

    @Test fun onlyDefaultWlanAp() {
        assertTrue(AnwSubnet.eligible("wlan0", "192.168.43.1"))
        assertFalse(AnwSubnet.eligible("usb1", "192.168.43.1"))
        assertFalse(AnwSubnet.eligible("wlan0", "192.168.47.1"))
        assertFalse(AnwSubnet.eligible("wlan0", "192.168.43.2"))
    }

    @Test fun onlyFirstRealJoinTimeout() {
        assertTrue(AnwSubnet.retry(timeout, true, false, false, false, false))
        assertFalse(AnwSubnet.retry(timeout, false, false, false, false, false))
        assertFalse(AnwSubnet.retry(timeout, true, true, false, false, false))
        assertFalse(AnwSubnet.retry(timeout, true, false, true, false, false))
        assertFalse(AnwSubnet.retry(timeout, true, false, false, true, false))
        assertFalse(AnwSubnet.retry(timeout, true, false, false, false, true))
        assertFalse(AnwSubnet.retry(null, true, false, false, false, false))
        val busy = WirelessEndReason.Failed(WirelessStep.PHONE_JOIN, "busy")
        assertFalse(AnwSubnet.retry(busy, true, false, false, false, false))
    }

    @Test fun newListenerUsesVerifiedGatewayAndOriginalCredentials() {
        val ap = LocalHotspot("192.168.43.1", "test", "02:12:34:56:78:9a", "abcd1234", 2437, "wlan0",
            HotspotMacSource.INTERFACE, HotspotFrequencySource.ASSUMED_DEFAULT, HotspotSecurity.OK)
        val next = AnwSubnet.update(ap)
        assertEquals("192.168.47.1", next.localIp)
        assertEquals(ap.networkName, next.networkName)
        assertEquals(ap.passphrase, next.passphrase)
        assertEquals(ap.bssid, next.bssid)
        assertEquals(ap.frequencyMhz, next.frequencyMhz)
    }
}
