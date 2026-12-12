package io.github.gcbond.openhc.connection

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PendingControlPolicyTest {
    @Test fun processRestartWithinSameBootKeepsThePort() {
        assertTrue(PendingControlPolicy.canResume(42062, "boot-A", "boot-A"))
    }
    @Test fun rebootAndLegacyRecordsDoNotResumeStalePorts() {
        assertFalse(PendingControlPolicy.canResume(42062, "boot-A", "boot-B"))
        assertFalse(PendingControlPolicy.canResume(42062, null, "boot-A"))
        assertFalse(PendingControlPolicy.canResume(42062, "boot-A", null))
        assertFalse(PendingControlPolicy.canResume(42062, "", ""))
    }
    @Test fun onlyValidPortsMayResume() {
        for (port in listOf(-1, 0, 65536)) assertFalse(PendingControlPolicy.canResume(port, "a", "a"))
        assertTrue(PendingControlPolicy.canResume(65535, "a", "a"))
    }
}
