package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.auth.AuthFailure
import io.github.gcbond.openhc.core.auth.AuthMode
import io.github.gcbond.openhc.core.auth.HcError
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrustReconnectPolicyTest {
    @Test fun reconnectProofFailureStopsRetryOnEitherSide() {
        assertTrue(requiresRePairing(AuthMode.TRUSTED_RECONNECT, AuthFailure.Peer(17)))
        assertTrue(requiresRePairing(AuthMode.TRUSTED_RECONNECT, AuthFailure.Local(HcError.VERIFY_PROOF_FAILED)))
        assertTrue(requiresRePairing(null, AuthFailure.NotTrusted))
    }

    @Test fun pairingAndTransportErrorsAreNotClassifiedAsStaleTrust() {
        assertFalse(requiresRePairing(AuthMode.PIN_PAIRING, AuthFailure.Peer(17)))
        assertFalse(requiresRePairing(null, AuthFailure.Peer(17)))
        assertFalse(requiresRePairing(AuthMode.TRUSTED_RECONNECT, AuthFailure.Peer(18)))
        assertFalse(requiresRePairing(AuthMode.TRUSTED_RECONNECT, AuthFailure.ConnectionClosed(false)))
    }
}
