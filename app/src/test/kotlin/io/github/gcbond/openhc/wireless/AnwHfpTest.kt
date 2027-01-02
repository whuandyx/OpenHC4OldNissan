package io.github.gcbond.openhc.wireless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnwHfpTest {
    private val a = "12:34:56:78:90:12"
    private val b = "12:34:56:78:90:13"

    @Test fun releaseRequiresSamePhoneAndDurableRecord() {
        val session = HfpProjection(Any(), a)
        assertFalse(session.canRelease(null, null))
        assertFalse(session.canRelease(b, null))
        assertFalse(session.canRelease(a, b))
        assertTrue(session.canRelease(a, null))
        assertFalse(session.claim({ true }) { false })
        assertFalse(session.claim({ false }) { error("busy") })
        assertTrue(session.claim({ true }) { true })
        assertFalse(session.claim({ true }) { error("duplicate") })
        assertFalse(session.canRelease(a, a))
    }

    @Test fun onlyVerifiedSamePhoneAfterDownCanRearmAndRetriesAreBounded() {
        val session = HfpProjection(Any(), a)
        repeat(3) { index ->
            assertTrue(session.claim({ true }) { true })
            assertFalse(session.observe(a))
            assertFalse(session.observe(null))
            assertFalse(session.observe(b))
            assertEquals(index < 2, session.observe(a))
            assertFalse(session.observe(a))
            assertEquals(index < 2, session.canRelease(a, a))
        }
    }

    @Test fun teardownDuringCommitCancelsDisconnect() {
        val session = HfpProjection(Any(), a)
        var active = true
        assertFalse(session.claim({ active }) { active = false; true })
    }

    @Test fun processRestartOnlyRestoresSavedPhoneIntoIdleProfile() {
        val restore = HfpRestore()
        assertFalse(restore.ready(0, null, 0))
        assertFalse(restore.ready(1, a, 0))
        assertFalse(restore.ready(-1, a, 0))
        assertTrue(restore.ready(0, a, 0))
        restore.requested(100)
        assertFalse(restore.ready(0, a, 10000))
        assertTrue(restore.ready(0, a, 10100))
    }

    @Test fun managedDownUpCannotRedialButNextRealConnectionCan() {
        for (manualStop in listOf(false, true)) {
            val gate = AnwReconnectGate()
            gate.connected(a)
            if (manualStop) gate.stop()
            fun observe(phone: String?, managed: Boolean) =
                !gate.isManagedDisconnect(phone, managed) && gate.observe(phone, true, true, false)
            assertFalse(observe(null, true))
            assertFalse(observe(a, false))
            assertFalse(observe(null, false))
            assertTrue(observe(a, false))
        }
    }
}
