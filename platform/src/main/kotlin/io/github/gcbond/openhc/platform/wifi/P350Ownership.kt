package io.github.gcbond.openhc.platform.wifi

/** 仅由已认证的 ANW 会话实现，在后台线程核验旧网关。失败返回 null。 */
interface P350Gateway {
    fun resetIdleLink(stillIdle: () -> Boolean): Boolean
    fun prepareExisting(ip: String, stillOwned: () -> Boolean): String?
}

internal object P350Ownership {
    // 仅在本进程已关闭 OpenHC 热点后短期内检查。未知状态一律不动。
    fun staleLink(ageMs: Long, ap: Int, sta: Int, up: Boolean, hasAddress: Boolean): Boolean =
        ageMs in 0L..600_000L && ap == 11 && sta == 1 && up && !hasAddress

    fun reusable(ssid: String?, key: String?, wpa2: Boolean, addresses: Set<String>): String? {
        if (!isReserved(ssid) || !wpa2 || key == null || key.length !in 8..63 ||
            key.all { it == '*' } || key.any { it !in '!'..'~' || it == '"' }) return null
        return addresses.singleOrNull()?.takeIf { it == "192.168.43.1" || it == "192.168.47.1" }
    }

    // P350 实测关闭跨重启遗留热点耗时 5740 ms，期间不重复发起关闭。
    const val CLOSE_WAIT_MS = 8_000L

    // Android 4.4 AP 10/12 为关闭中、开启中，-1 为查询失败。STA 0/2/4 为切换中或未知。
    fun needsWait(ap: Int, station: Int, restoring: Boolean): Boolean =
        restoring || ap == 10 || ap == 12 || ap == -1 || (ap == 11 && station != 1 && station != 3)

    fun isReserved(ssid: String?): Boolean = ssid?.removeSurrounding("\"")?.startsWith("OpenHC-") == true
}
