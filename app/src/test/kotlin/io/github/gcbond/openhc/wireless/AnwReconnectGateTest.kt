package io.github.gcbond.openhc.wireless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnwReconnectGateTest {
    private val gate = AnwReconnectGate()
    private val a = "AA:BB:CC:DD:12:34"
    private val b = "11:22:33:44:12:34"
    private fun observe(phone: String? = a, known: Boolean = true, enabled: Boolean = true, busy: Boolean = false) =
        gate.observe(phone, known, enabled, busy)

    @Test fun removeExactlyOnePhoneEvenWithMatchingSuffix() {
        val phones = listOf(a, b)
        val remaining = AnwPhoneChoices.without(phones, a.lowercase())
        assertEquals(listOf(b), remaining)
        assertFalse(AnwPhoneChoices.canDial(a, remaining.toSet(), selected = true, auto = true))
        assertTrue(AnwPhoneChoices.without(remaining, b).isEmpty())
        assertFalse(AnwPhoneChoices.suffix(phones, a) == AnwPhoneChoices.suffix(phones, b))
    }

    @Test fun selectionOnlyOverridesAutomaticSettingForKnownPhones() {
        assertTrue(AnwPhoneChoices.canDial(a, setOf(a), selected = true, auto = false))
        assertFalse(AnwPhoneChoices.canDial(a, setOf(a), selected = false, auto = false))
        assertFalse(AnwPhoneChoices.canDial(b, setOf(a), selected = true, auto = false))
    }

    @Test fun startupAndRepeatedEventsDialOnce() {
        assertTrue(observe())
        repeat(4) { assertFalse(observe()) }
        assertFalse(observe(null))
        assertTrue(observe())
    }

    @Test fun manualStopWaitsForRealDisconnect() {
        gate.stop()
        assertFalse(observe())
        assertFalse(observe(b))
        assertFalse(observe(null))
        assertTrue(observe())
    }

    @Test fun neverDialUnknownOrDisabled() {
        assertFalse(observe(known = false))
        assertFalse(observe(enabled = false))
        assertTrue(observe())
        assertFalse(observe(b, known = false))
        assertTrue(observe(b))
    }

    @Test fun busyDoesNotConsumeTheNextVerifiedObservation() {
        assertFalse(observe(busy = true))
        assertTrue(observe())
        assertFalse(observe())
        gate.connected(b)
        assertFalse(observe(b))
        assertFalse(observe(null))
        assertTrue(observe())
    }

    @Test fun preflightClearsOnAbortOrSessionStart() {
        val checking = WirelessReducer.reduce(WirelessUiState(), WirelessSignal.AnwChecking(true))
        assertTrue(checking.anwChecking)
        assertFalse(WirelessReducer.reduce(checking, WirelessSignal.AnwChecking(false)).anwChecking)
        assertFalse(WirelessReducer.reduce(checking, WirelessSignal.Blocked(WirelessNotice.WiredActive)).anwChecking)
        val dialing = WirelessReducer.reduce(checking, WirelessSignal.AttemptStarted(1, anwReconnect = true))
        assertFalse(dialing.anwChecking)
        assertEquals(dialing, WirelessReducer.reduce(dialing, WirelessSignal.AnwChecking(true)))
    }

    @Test fun outboundAttemptHasNoQrAndDoesNotLeakIntoManualAttempt() {
        val first = WirelessReducer.reduce(WirelessUiState(), WirelessSignal.AttemptStarted(1, anwReconnect = true))
        assertTrue(first.anwReconnect)
        assertEquals("正在自动回连 HiCar", first.anwProgressTitle())
        assertEquals("正在回连所选手机", first.copy(anwSelected = true).anwProgressTitle())
        assertEquals(null, first.copy(phase = WirelessPhase.PROJECTING).anwProgressTitle())
        assertFalse(first.autoReconnect)
        assertTrue(first.qrCode == null)
        val end = WirelessReducer.reduce(first, WirelessSignal.AttemptFinished(WirelessEndCause.UserStop))
        assertFalse(end.anwReconnect)
        val manual = WirelessReducer.reduce(end, WirelessSignal.AttemptStarted(2))
        assertFalse(manual.anwReconnect)
        assertEquals(null, manual.anwProgressTitle())
    }
}
