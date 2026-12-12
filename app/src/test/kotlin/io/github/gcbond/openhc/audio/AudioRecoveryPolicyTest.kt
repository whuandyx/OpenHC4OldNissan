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
    @Test fun resetupAndFormatReplacementWaitForTheSameOwnerRelease() {
        data class Key(val dataSession: String, val lane: Int)
        class FakeOwner {
            var closeRequests = 0
            var released = false
        }

        val old = FakeOwner()
        val key = Key("session-1", 7)
        val gate = AudioReleaseGate<Key, FakeOwner>(
            requestClose = { it.closeRequests++ },
            isReleased = { it.released },
        )
        assertEquals(true, gate.register(key, old))
        // close is a request only; the owner remains unreleased until its own thread finishes.
        assertEquals(true, gate.requestClose(key, old))
        assertEquals(true, gate.requestClose(key, old))
        assertEquals(1, old.closeRequests)
        assertEquals(AudioReleaseGateDecision.WAIT, gate.beforeCreate(key))

        // A RESETUP or format change reuses this same session/lane key.
        val replacement = FakeOwner()
        assertEquals(false, gate.register(key, replacement))
        old.released = true
        assertEquals(AudioReleaseGateDecision.READY, gate.beforeCreate(key))
        assertEquals(0, gate.pendingCount())
        assertEquals(true, gate.register(key, replacement))
        assertEquals(AudioReleaseGateDecision.WAIT, gate.beforeCreate(key))
    }

    @Test fun gateCleanupDoesNotWaitForAnUnreleasedOwner() {
        class FakeOwner {
            var closeRequests = 0
            var released = false
        }

        val owner = FakeOwner()
        val gate = AudioReleaseGate<String, FakeOwner>(
            requestClose = { it.closeRequests++ },
            isReleased = { it.released },
        )
        assertEquals(true, gate.register("session", owner))
        assertEquals(true, gate.requestClose("session", owner))
        gate.clear()
        assertEquals(0, gate.pendingCount())
        assertEquals(1, owner.closeRequests)
        assertEquals(false, owner.released)
    }
    @Test fun closeCallbackDoesNotHoldGateLockOrBlockConcurrentCleanup() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        val checked = java.util.concurrent.CountDownLatch(1)
        val owner = Any()
        val gate = AudioReleaseGate<String, Any>(requestClose = {
            entered.countDown(); finish.await(2, java.util.concurrent.TimeUnit.SECONDS)
        }, isReleased = { false })
        gate.register("stream", owner)
        val closer = Thread { gate.requestClose("stream", owner) }.apply { isDaemon = true; start() }
        assertEquals(true, entered.await(1, java.util.concurrent.TimeUnit.SECONDS))
        val cleanup = Thread { gate.beforeCreate("stream"); gate.clear(); checked.countDown() }.apply { isDaemon = true; start() }
        try { assertEquals(true, checked.await(1, java.util.concurrent.TimeUnit.SECONDS)) }
        finally { finish.countDown(); closer.join(1000); cleanup.join(1000) }
        assertEquals(0, gate.pendingCount())
    }

}
