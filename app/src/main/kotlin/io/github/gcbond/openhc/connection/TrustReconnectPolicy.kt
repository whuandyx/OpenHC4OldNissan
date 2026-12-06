package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.auth.AuthFailure
import io.github.gcbond.openhc.core.auth.AuthMode
import io.github.gcbond.openhc.core.auth.HcError

/** 信任记录缺失或免码证明失败，继续拔插重试不能修复；应结束重试，提示重新配对。 */
internal fun requiresRePairing(mode: AuthMode?, failure: AuthFailure): Boolean =
    failure === AuthFailure.NotTrusted ||
        (mode == AuthMode.TRUSTED_RECONNECT && when (failure) {
            is AuthFailure.Peer -> failure.errorCode == HcError.VERIFY_PROOF_FAILED.code
            is AuthFailure.Local -> failure.error == HcError.VERIFY_PROOF_FAILED
            else -> false
        })
