package io.github.gcbond.openhc.wireless

/** The controller thread either attaches the verified binding to this attempt or releases it. */
internal inline fun <T : Any> withPendingBinding(
    pending: T?,
    active: () -> T?,
    release: (T) -> Unit,
    start: () -> Unit,
) {
    try {
        start()
    } finally {
        if (pending != null && active() !== pending) release(pending)
    }
}
