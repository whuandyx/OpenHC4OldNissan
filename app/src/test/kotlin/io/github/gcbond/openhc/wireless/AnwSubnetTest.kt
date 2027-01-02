package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.core.session.WirelessEndReason
import io.github.gcbond.openhc.core.session.WirelessStep
import io.github.gcbond.openhc.platform.wifi.*
import kotlin.test.*

class AnwSubnetTest {
    private val timeout = WirelessEndReason.Failed(WirelessStep.PHONE_JOIN, "timeout", phoneJoinTimeout = true)

    @Test fun resetOncePerAttemptOnlyInRootMode() {
        val reset = IdleLinkReset()
        assertFalse(reset.claim(false, true))
        assertFalse(reset.claim(true, false))
        assertTrue(reset.claim(true, true))
        assertFalse(reset.claim(true, true))
        assertTrue(IdleLinkReset().claim(true, true))
    }

    @Test fun reuse47WithoutRootAndOnlySwitch43Once() {
        val a = AnwSubnet.DEFAULT
        val b = AnwSubnet.ALTERNATE
        var calls = 0
        val change = { calls++; true }
        assertEquals(b, AnwSubnet.existing(b, true, change) { it == b })
        assertEquals(a, AnwSubnet.existing(a, false, change) { it == a })
        assertNull(AnwSubnet.existing(b, false, change) { true })
        assertNull(AnwSubnet.existing("192.168.1.1", true, change) { true })
        assertEquals(0, calls)
        assertEquals(b, AnwSubnet.existing(a, true, change) { it == b })
        assertEquals(1, calls)
        assertNull(AnwSubnet.existing(a, true, { false }) { error("must not publish") })
        assertNull(AnwSubnet.existing(a, true, change) { false })
        assertNull(AnwSubnet.existing(b, true, change) { false })
        assertEquals(2, calls)
    }

    @Test fun chooseGatewayForScanAndReconnect() {
        assertTrue(AnwSubnetMode.parse(null).useAlternate(null, false))
        assertTrue(AnwSubnetMode.parse(null).useAlternate(AnwSubnet.DEFAULT, false))
        val auto = AnwSubnetMode.parse("AUTO")
        assertFalse(auto.useAlternate(null, false))
        assertTrue(auto.useAlternate(AnwSubnet.ALTERNATE, false))
        assertTrue(auto.useAlternate(AnwSubnet.DEFAULT, true))
        assertFalse(AnwSubnetMode.DEFAULT.useAlternate(AnwSubnet.ALTERNATE, true))
        assertTrue(AnwSubnetMode.ALTERNATE.useAlternate(null, false))
        assertFalse(AnwSubnetMode.parse("invalid").useAlternate("bad", false))
    }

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
