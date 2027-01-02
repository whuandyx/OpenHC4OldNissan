package io.github.gcbond.openhc.wireless

/** Controller-thread only. A verified disconnect (not a broadcast alone) resets the attempt. */
internal class AnwReconnectGate {
    private var handled: String? = null
    private var stopped = false

    fun connected(address: String) { handled = address }

    // ANW 28 is a temporary routing change, not a new ignition cycle.
    fun isManagedDisconnect(address: String?, switching: Boolean) =
        address == null && switching && handled != null

    fun stop() { stopped = true }

    fun observe(address: String?, known: Boolean, enabled: Boolean, busy: Boolean): Boolean {
        if (address == null) {
            handled = null
            stopped = false
            return false
        }
        if (!enabled || !known || stopped || handled == address || busy) return false
        handled = address
        return true
    }
}

/** 列表展示与实际拨号均使用完整地址，不能按尾号判断同一台手机。 */
internal object AnwPhoneChoices {
    fun without(phones: List<String>, address: String) =
        phones.filterNot { it.equals(address, ignoreCase = true) }

    fun canDial(address: String, known: Set<String>, selected: Boolean, auto: Boolean): Boolean =
        (selected || auto) && known.any { it.equals(address, ignoreCase = true) }

    fun suffix(phones: List<String>, address: String): String {
        for (length in listOf(5, 8, 11, 14)) {
            val tail = address.takeLast(length)
            if (phones.count { it.endsWith(tail, ignoreCase = true) } == 1) return tail
        }
        return "手机 ${phones.indexOf(address) + 1}"
    }
}
