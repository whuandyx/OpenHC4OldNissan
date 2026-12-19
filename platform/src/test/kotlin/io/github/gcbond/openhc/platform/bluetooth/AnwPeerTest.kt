package io.github.gcbond.openhc.platform.bluetooth

import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AnwPeerTest {
    private val local = "10:11:12:13:14:15"
    private val peer = "AA:BB:CC:DD:EE:FF"

    @Test fun preservesOctetOrder() {
        for (raw in listOf("aabbccddeeff", " aa-bb-cc-dd-ee-ff ", peer)) {
            assertEquals(peer, AnwPeer.select(1, raw, local))
        }
    }

    @Test fun rejectsStaleOrSelfAddress() {
        for (state in listOf(-1, 0, 2, 3)) assertNull(AnwPeer.select(state, peer, local))
        assertNull(AnwPeer.select(1, "101112131415", local))
        assertNull(AnwPeer.select(1, peer, null))
    }

    @Test fun rejectsInvalidOrRedactedAddress() {
        for (raw in listOf(null, "", "00:00:00:00:00:00", "FFFFFFFFFFFF", "020000000000",
            "a:b:b:c:c:dd", "aa:bb-cc:dd:ee:ff", "GG1122334455")) {
            assertNull(AnwPeer.select(1, raw, local))
        }
    }

    @Test fun acceptsOnlyTheControlService() {
        assertTrue(AnwPeer.isControlService(16, 0xfe35, 0, null))
        assertTrue(AnwPeer.isControlService(16, -459, 0, null))
        assertTrue(AnwPeer.isControlService(32, 0, 0xfe35, null))
        val guid = AnwPeer.controlGuid()
        assertEquals("35fe000000000010800000805f9b34fb", guid.joinToString("") { "%02x".format(it) })
        assertTrue(AnwPeer.isControlService(128, 0, 0, guid))
        guid[0] = 0x36
        assertFalse(AnwPeer.isControlService(128, 0xfe35, 0, guid))
        assertFalse(AnwPeer.isControlService(16, 0xfe36, 0, null))
        assertFalse(AnwPeer.isControlService(0, 0, 0, AnwPeer.controlGuid()))
    }

    @Test fun refreshSentinelIsNeverDialed() {
        assertEquals(6, AnwPeer.confirmedChannel(254, 6, 6))
        assertEquals(4, AnwPeer.confirmedChannel(4, 4, 4))
        for ((refresh, first, second) in listOf(Triple(254, 254, 254), Triple(254, 4, 6),
            Triple(4, 6, 6), Triple(254, 0, 0), Triple(254, 31, 31))) {
            kotlin.test.assertFailsWith<java.io.IOException> { AnwPeer.confirmedChannel(refresh, first, second) }
        }
    }
}
