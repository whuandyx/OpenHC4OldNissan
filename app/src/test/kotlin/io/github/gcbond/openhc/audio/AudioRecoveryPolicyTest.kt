package io.github.gcbond.openhc.audio

import org.junit.Test
import kotlin.test.assertEquals

class AudioRecoveryPolicyTest {
    @Test fun normalPauseNeverRequestsReplacement() {
        assertEquals(
            AudioRecoveryDecision.NOT_FATAL,
            AudioRecoveryPolicy.decideFatal(
                fatal = false,
                state = AudioRecoveryState(),
                nowMillis = 10_000,
            ),
        )
    }

    @Test fun deadStreamReplacementIsCooldownBoundedAndLimited() {
        val first = AudioRecoveryPolicy.recordAttempt(AudioRecoveryState(), 10_000)
        assertEquals(
            AudioRecoveryDecision.COOLDOWN,
            AudioRecoveryPolicy.decideReplacement(first, 10_500),
        )
        assertEquals(
            AudioRecoveryDecision.ALLOW,
            AudioRecoveryPolicy.decideReplacement(first, 11_000),
        )

        val second = AudioRecoveryPolicy.recordAttempt(
            AudioRecoveryPolicy.replacementCreated(first),
            11_000,
        )
        assertEquals(
            AudioRecoveryDecision.LIMIT,
            AudioRecoveryPolicy.decideFatal(fatal = true, state = second, nowMillis = 20_000),
        )
        assertEquals(false, AudioRecoveryPolicy.replacementCreated(second).awaitingReplacement)
    }

    @Test fun successfulReplacementRetainsAttemptBudgetForThisSession() {
        val attempted = AudioRecoveryPolicy.recordAttempt(AudioRecoveryState(), 1_000)
        val created = AudioRecoveryPolicy.replacementCreated(attempted)
        assertEquals(false, created.awaitingReplacement)
        assertEquals(1, created.attempts)
        assertEquals(
            AudioRecoveryDecision.ALLOW,
            AudioRecoveryPolicy.decideFatal(fatal = true, state = created, nowMillis = 2_000),
        )
    }

    @Test fun stablePlaybackDoesNotResetThePerSessionBudget() {
        val first = AudioRecoveryPolicy.replacementCreated(
            AudioRecoveryPolicy.recordAttempt(AudioRecoveryState(), 1_000),
        )
        val second = AudioRecoveryPolicy.recordAttempt(first, 3_000)
        assertEquals(2, second.attempts)
        assertEquals(
            AudioRecoveryDecision.LIMIT,
            AudioRecoveryPolicy.decideFatal(fatal = true, state = second, nowMillis = 5_000),
        )
    }

    @Test fun successfulRecoveryKeepsTheNegotiatedFormat() {
        assertEquals(
            true,
            AudioRecoveryPolicy.retainsFormat(48_000, 2, "PCM_16", 48_000, 2, "PCM_16"),
        )
        assertEquals(
            false,
            AudioRecoveryPolicy.retainsFormat(48_000, 2, "PCM_16", 44_100, 2, "PCM_16"),
        )
    }
    @Test fun unreleasedOldPlayerGatesResetupAndFormatReplacement() {
        assertEquals(
            AudioReleaseGateDecision.WAIT,
            AudioReleaseGatePolicy.beforeCreate(pending = true, released = false),
        )
        assertEquals(
            AudioReleaseGateDecision.READY,
            AudioReleaseGatePolicy.beforeCreate(pending = true, released = true),
        )
    }

    @Test fun alreadyReleasedOldPlayerCanBeRemovedFromTheGate() {
        assertEquals(false, AudioReleaseGatePolicy.shouldKeepPending(released = true))
        assertEquals(true, AudioReleaseGatePolicy.shouldKeepPending(released = false))
        assertEquals(
            AudioReleaseGateDecision.READY,
            AudioReleaseGatePolicy.beforeCreate(pending = false, released = false),
        )
    }
}
