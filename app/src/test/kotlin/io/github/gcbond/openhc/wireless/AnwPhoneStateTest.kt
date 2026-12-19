package io.github.gcbond.openhc.wireless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnwPhoneStateTest {
    @Test fun onlyStartupBypassesDebounce() {
        assertEquals(0L, AnwTrigger.STARTUP.initialDelayMillis)
        for (source in listOf(AnwTrigger.HFP_UP, AnwTrigger.HFP_DOWN, AnwTrigger.WAKE, AnwTrigger.FOREGROUND)) {
            assertEquals(250L, source.initialDelayMillis)
        }
        assertNull(AnwTrigger.STARTUP.retryDelay(AnwPhoneState.Phase.CONNECTED, 0))
    }

    @Test fun startupWithPhoneUsesOnlyMaskedSuffixAndFullIdentityMatch() {
        val peer = "AA:BB:CC:DD:12:34"
        val result = AnwPhoneState.fromQuery(peer, setOf("aabbccdd1234"))
        assertTrue(result.known)
        assertEquals("12:34", result.suffix)
        assertFalse(result.toString().contains(peer))
        assertFalse(AnwPhoneState.fromQuery(peer, setOf("11:22:33:44:12:34")).known)
        assertNull(AnwTrigger.STARTUP.retryDelay(result.phase, 0))
    }

    @Test fun eventsOnlyAcceptHandsFreeProfile() {
        assertEquals(AnwTrigger.HFP_UP, AnwTrigger.hfp(0, 1, false))
        assertEquals(AnwTrigger.HFP_DOWN, AnwTrigger.hfp(0, 0, false))
        assertEquals(AnwTrigger.HFP_DOWN, AnwTrigger.hfp(0, 1, true))
        for (profile in listOf(-1, 2, 8, 17)) assertNull(AnwTrigger.hfp(profile, 1, false))
        assertNull(AnwTrigger.hfp(0, -1, false))
    }

    @Test fun emptyOrInvalidQueryNeverShowsPreviousPhone() {
        assertEquals(AnwPhoneState.Phase.DISCONNECTED, AnwPhoneState.fromQuery(null, emptySet()).phase)
        assertEquals(AnwPhoneState.Phase.UNAVAILABLE, AnwPhoneState.fromQuery("000000000000", emptySet()).phase)
    }

    @Test fun delayedServiceAndOutOfOrderEventsHaveBoundedRetries() {
        for (source in AnwTrigger.values()) {
            assertEquals(listOf(800L, 2500L, 6000L, null),
                (0..3).map { source.retryDelay(AnwPhoneState.Phase.UNAVAILABLE, it) })
        }
        for (source in listOf(AnwTrigger.STARTUP, AnwTrigger.WAKE, AnwTrigger.HFP_UP)) {
            assertEquals(800L, source.retryDelay(AnwPhoneState.Phase.DISCONNECTED, 0))
        }
        assertEquals(800L, AnwTrigger.HFP_DOWN.retryDelay(AnwPhoneState.Phase.CONNECTED, 0))
        assertNull(AnwTrigger.HFP_DOWN.retryDelay(AnwPhoneState.Phase.DISCONNECTED, 0))
        assertNull(AnwTrigger.HFP_UP.retryDelay(AnwPhoneState.Phase.CONNECTED, 0))
    }
}
