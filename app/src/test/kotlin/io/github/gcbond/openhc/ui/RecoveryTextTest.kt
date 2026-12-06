package io.github.gcbond.openhc.ui

import io.github.gcbond.openhc.connection.RecoveryStatus
import io.github.gcbond.openhc.connection.RecoveryUiState
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecoveryTextTest {
    @Test fun idleIsQuietAndWaitingExplainsTheBudget() {
        assertEquals("", recoveryMessage(RecoveryUiState()))
        val waiting = recoveryMessage(RecoveryUiState(status = RecoveryStatus.WAITING, retriesUsed = 2, maxRetries = 3, nextDelayMs = 5000))
        assertTrue(waiting.contains("5 秒"))
        assertTrue(waiting.contains("2/3"))
        assertTrue(recoveryMessage(RecoveryUiState(status = RecoveryStatus.EXHAUSTED)).contains("手动"))
    }
}
