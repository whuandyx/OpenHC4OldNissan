package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.auth.AuthFailure
import io.github.gcbond.openhc.core.session.EndReason
import io.github.gcbond.openhc.platform.usb.WiredEndReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WiredRecoveryPolicyTest {

    private val enabled = WiredRecoveryConfig(enabled = true)

    @Test
    fun defaultBudgetIsBoundedAndUsesTheThreeBackoffs() {
        assertEquals(3, enabled.boundedMaxRetries)
        assertEquals(2_000L, WiredRecoveryPolicy.next(
            EndCause.Wired(WiredEndReason.LINK_LOST, null), 0, false, true, true, true, enabled,
        )?.delayMillis)
        assertEquals(5_000L, WiredRecoveryPolicy.next(
            EndCause.Wired(WiredEndReason.LINK_LOST, null), 1, false, true, true, true, enabled,
        )?.delayMillis)
        assertEquals(10_000L, WiredRecoveryPolicy.next(
            EndCause.Wired(WiredEndReason.LINK_LOST, null), 2, false, true, true, true, enabled,
        )?.delayMillis)
        assertNull(WiredRecoveryPolicy.next(
            EndCause.Wired(WiredEndReason.LINK_LOST, null), 3, false, true, true, true, enabled,
        ))
    }

    @Test
    fun neverRetriesWhenReplugGateIsRequired() {
        val cause = EndCause.Wired(WiredEndReason.LINK_LOST, "detail")
        assertNull(WiredRecoveryPolicy.next(cause, 0, replugRequired = true, phonePresent = true, gateOpen = true, connectionWanted = true, config = enabled))
        assertNull(WiredRecoveryPolicy.next(cause, 0, replugRequired = false, phonePresent = true, gateOpen = false, connectionWanted = true, config = enabled))
        assertNull(WiredRecoveryPolicy.next(cause, 0, replugRequired = false, phonePresent = true, gateOpen = true, connectionWanted = true, config = enabled, cleanupComplete = false))
    }

    @Test
    fun requiresPhoneAndAnActiveUserRequest() {
        val cause = EndCause.Failure("temporary")
        assertNull(WiredRecoveryPolicy.next(cause, 0, false, phonePresent = false, gateOpen = true, connectionWanted = true, config = enabled))
        assertNull(WiredRecoveryPolicy.next(cause, 0, false, phonePresent = true, gateOpen = true, connectionWanted = false, config = enabled))
        assertNull(WiredRecoveryPolicy.next(cause, 0, false, phonePresent = true, gateOpen = true, connectionWanted = true, config = enabled.copy(enabled = false)))
    }

    @Test
    fun authAndUserProjectionEndAreNeverTransient() {
        val causes = listOf(
            EndCause.UserStop,
            EndCause.Session(EndReason.AuthFailed(AuthFailure.NotTrusted)),
            EndCause.Session(EndReason.ProjectionEnded(io.github.gcbond.openhc.core.hisight.HiSightEndReason.PEER_TEARDOWN)),
            EndCause.Wired(WiredEndReason.USB_PERMISSION_DENIED, null),
            EndCause.Wired(WiredEndReason.VPN_CONSENT_REQUIRED, null),
            EndCause.Wired(WiredEndReason.PHONE_DID_NOT_SWITCH, null),
            EndCause.Wired(WiredEndReason.PHONE_UNPLUGGED, null),
            EndCause.Wired(WiredEndReason.VPN_REVOKED, null),
        )
        causes.forEach { assertFalse(WiredRecoveryPolicy.isTransient(it), it.toString()) }
        causes.forEach {
            assertNull(WiredRecoveryPolicy.next(it, 0, false, true, true, true, enabled))
        }
    }

    @Test
    fun transientSessionAndWiredFailuresAreAllowedOnlyBeforeReplugRequirement() {
        assertTrue(WiredRecoveryPolicy.isTransient(EndCause.Session(EndReason.KeepAliveTimeout(io.github.gcbond.openhc.core.dmsdp.KeepAliveMode.UDP))))
        assertTrue(WiredRecoveryPolicy.isTransient(EndCause.Wired(WiredEndReason.CAR_INFO_FAILED, null)))
        assertEquals(2_000L, WiredRecoveryPolicy.next(
            EndCause.Session(EndReason.ControlHandshakeTimeout), 0, false, true, true, true, enabled,
        )?.delayMillis)
        assertNull(WiredRecoveryPolicy.next(
            EndCause.Session(EndReason.ControlHandshakeTimeout), 0, true, true, true, true, enabled,
        ))
    }

    @Test
    fun refreshKeepsTheReservedLastRetryButDoesNotReviveExhaustedBudget() {
        assertEquals(
            RecoveryStatus.WAITING,
            WiredRecoveryPolicy.refreshedStatus(RecoveryStatus.WAITING, retriesUsed = 1, maxRetries = 1, enabled = true),
        )
        assertEquals(
            RecoveryStatus.EXHAUSTED,
            WiredRecoveryPolicy.refreshedStatus(RecoveryStatus.EXHAUSTED, retriesUsed = 1, maxRetries = 1, enabled = true),
        )
        assertEquals(
            RecoveryStatus.EXHAUSTED,
            WiredRecoveryPolicy.refreshedStatus(RecoveryStatus.WAITING, retriesUsed = 2, maxRetries = 1, enabled = true),
        )
    }

    @Test
    fun exhaustedBudgetBlocksAutomaticUsbStartButAllowsManualButton() {
        assertTrue(WiredRecoveryPolicy.blocksAutomaticTrigger(RecoveryStatus.EXHAUSTED, StartTrigger.USB_ATTACH))
        assertFalse(WiredRecoveryPolicy.blocksAutomaticTrigger(RecoveryStatus.EXHAUSTED, StartTrigger.BUTTON))
        assertFalse(WiredRecoveryPolicy.blocksAutomaticTrigger(RecoveryStatus.IDLE, StartTrigger.USB_ATTACH))
    }

    @Test
    fun cancelledRecoveryRequiresAnExplicitButtonBeforeUsbOrForegroundStarts() {
        assertTrue(WiredRecoveryPolicy.blocksAfterRecoveryCancel(true, StartTrigger.USB_ATTACH))
        assertFalse(WiredRecoveryPolicy.blocksAfterRecoveryCancel(true, StartTrigger.BUTTON))
        assertFalse(WiredRecoveryPolicy.blocksAfterRecoveryCancel(false, StartTrigger.USB_ATTACH))
    }
}
