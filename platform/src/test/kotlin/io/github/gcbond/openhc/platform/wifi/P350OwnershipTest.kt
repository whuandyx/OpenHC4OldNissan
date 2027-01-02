package io.github.gcbond.openhc.platform.wifi

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class P350OwnershipTest {
    @Test fun onlyRecentUnnumberedUpLinkWithBothRadiosOff() {
        assertTrue(P350Ownership.staleLink(150000, 11, 1, true, false))
        for (ap in listOf(-1, 10, 12, 13, 14)) assertFalse(P350Ownership.staleLink(50, ap, 1, true, false))
        for (sta in listOf(0, 2, 3, 4)) assertFalse(P350Ownership.staleLink(50, 11, sta, true, false))
        assertFalse(P350Ownership.staleLink(1, 11, 1, true, true))
        assertFalse(P350Ownership.staleLink(1, 11, 1, false, false))
        assertFalse(P350Ownership.staleLink(600001, 11, 1, true, false))
    }

    @Test fun requireReservedWpa2WithReadableCredentialsAndOneKnownGateway() {
        val a = "192.168.43.1"
        val b = "192.168.47.1"
        fun allowed(name: String = "OpenHC-1234", key: String? = "12345678", wpa: Boolean = true,
                    ips: Set<String> = setOf(a)) = P350Ownership.reusable(name, key, wpa, ips) != null
        assertTrue(allowed())
        assertTrue(allowed(ips = setOf(b)))
        assertFalse(allowed(name = "AndroidAP"))
        assertFalse(allowed(wpa = false))
        for (key in listOf(null, "", "*", "********", "1234567")) assertFalse(allowed(key = key))
        for (ips in listOf(emptySet(), setOf(a, b), setOf("192.168.43.2"))) assertFalse(allowed(ips = ips))
    }

    @Test fun waitForTransitionsWithoutDelayingStableStates() {
        for (ap in listOf(-1, 10, 12)) assertTrue(P350Ownership.needsWait(ap, 1, false))
        for (sta in listOf(0, 2, 4)) assertTrue(P350Ownership.needsWait(11, sta, false))
        assertTrue(P350Ownership.needsWait(11, 1, true))
        for (sta in listOf(1, 3)) assertFalse(P350Ownership.needsWait(11, sta, false))
        assertFalse(P350Ownership.needsWait(13, 4, false))
    }
    @Test fun onlyReservedPrefix() {
        for (name in listOf("OpenHC-3410", "\"OpenHC-1234\"", "OpenHC-old")) {
            assertTrue(P350Ownership.isReserved(name))
        }
        for (name in listOf(null, "", "OpenHC", "openhc-1234", "phone-OpenHC-1234", "AndroidAP")) {
            assertFalse(P350Ownership.isReserved(name))
        }
    }
}
