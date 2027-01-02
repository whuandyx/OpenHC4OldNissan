package io.github.gcbond.openhc.wireless

import io.github.gcbond.openhc.platform.wifi.P350Gateway
import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import io.github.gcbond.openhc.core.session.WirelessEndReason
import io.github.gcbond.openhc.platform.wifi.LocalHotspot
import io.github.gcbond.openhc.platform.wifi.LocalHotspotEvents
import io.github.gcbond.openhc.platform.wifi.LocalHotspotHandle
import io.github.gcbond.openhc.settings.DiagnosticLog
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket

internal enum class AnwSubnetMode(val label: String) {
    AUTO("自动记忆上次成功网段"), DEFAULT("固定 192.168.43.1"), ALTERNATE("固定 192.168.47.1（需 Root）");

    fun useAlternate(last: String?, retry: Boolean) =
        this == ALTERNATE || (this == AUTO && (retry || last == AnwSubnet.ALTERNATE))

    companion object {
        fun parse(value: String?) = if (value == null) ALTERNATE else values().firstOrNull { it.name == value } ?: AUTO
    }
}

internal object AnwSubnet {
    const val DEFAULT = "192.168.43.1"
    const val ALTERNATE = "192.168.47.1"
    fun existing(ip: String, alternate: Boolean, switch: () -> Boolean, verify: (String) -> Boolean): String? {
        val target = if (alternate) ALTERNATE else DEFAULT
        if (ip != target && !(ip == DEFAULT && alternate && switch())) return null
        return target.takeIf(verify)
    }

    fun eligible(name: String, ip: String) = name == "wlan0" && ip == DEFAULT

    fun retry(reason: WirelessEndReason?, defaultAp: Boolean, alreadyRetried: Boolean,
              stopped: Boolean, projected: Boolean, wired: Boolean) =
        defaultAp && !alreadyRetried && !stopped && !projected && !wired &&
            reason is WirelessEndReason.Failed && reason.phoneJoinTimeout &&
            reason.step == io.github.gcbond.openhc.core.session.WirelessStep.PHONE_JOIN

    fun neighborVisible(mac: String): Boolean {
        val expected = mac.replace(":", "").replace("-", "")
        if (expected.length != 12 || expected.all { it == '0' }) return false
        return runCatching {
            java.io.File("/proc/net/arp").useLines { rows ->
                rows.any { line ->
                    val fields = line.trim().split(Regex(" +"))
                    fields.size >= 6 && fields[5] == "wlan0" && fields[2] == "0x2" &&
                        fields[0].startsWith("192.168.43.") && fields[3].replace(":", "").equals(expected, true)
                }
            }
        }.getOrDefault(false)
    }

    fun update(ap: LocalHotspot) = LocalHotspot(ALTERNATE, ap.networkName, ap.bssid, ap.passphrase,
        ap.frequencyMhz, ap.interfaceName, ap.bssidSource, ap.frequencySource, ap.security)
}

/** 同一连接内的两轮建网共享一次恢复机会。 */
internal class IdleLinkReset {
    private val used = java.util.concurrent.atomic.AtomicBoolean()
    fun claim(alternate: Boolean, idle: Boolean) = alternate && idle && used.compareAndSet(false, true)
}

/** Only wraps a P350 app-owned hotspot. Stopping its owner removes the temporary wlan0 address. */
internal class AnwSubnetEvents(
    private val app: Context,
    private val delegate: LocalHotspotEvents,
    private val useAlternate: Boolean,
    private val linkReset: IdleLinkReset,
    private val cancelled: () -> Boolean,
    private val onGateway: (String) -> Unit,
) : LocalHotspotEvents by delegate, P350Gateway {
    @Volatile private var verifiedExisting: String? = null

    override fun resetIdleLink(stillIdle: () -> Boolean): Boolean {
        if (ended || cancelled() || !linkReset.claim(useAlternate, stillIdle())) return false
        return runGuarded(RESET_LINK, "清理空闲 wlan0", 3000L, stillIdle)
    }

    override fun prepareExisting(ip: String, stillOwned: () -> Boolean): String? {
        if (!active() || !stillOwned()) return null
        return AnwSubnet.existing(ip, useAlternate, { switchAddress(stillOwned) }) { target ->
            if (!active() || !stillOwned() || !hasAddress(target)) return@existing false
            ServerSocket(0, 1, InetAddress.getByName(target)).close()
            true
        }.also { verifiedExisting = it }
    }

    @Volatile private var ended = false

    fun handle(owner: LocalHotspotHandle) = object : LocalHotspotHandle by owner {
        override fun stop() {
            ended = true
            owner.stop()
        }
    }

    override fun onLost(message: String) {
        ended = true
        delegate.onLost(message)
    }

    override fun onReady(hotspot: LocalHotspot) {
        if (ended || cancelled()) return
        if (verifiedExisting == AnwSubnet.ALTERNATE && useAlternate && hotspot.interfaceName == "wlan0" && hotspot.localIp == AnwSubnet.ALTERNATE) {
            onGateway(AnwSubnet.ALTERNATE)
            delegate.onReady(hotspot)
            return
        }
        if (!AnwSubnet.eligible(hotspot.interfaceName, hotspot.localIp)) {
            if (useAlternate) delegate.onFailed("备用网段要求 wlan0 的初始网关为 192.168.43.1")
            else delegate.onReady(hotspot)
            return
        }
        if (!useAlternate) {
            onGateway(AnwSubnet.DEFAULT)
            delegate.onReady(hotspot)
            return
        }
        Thread({
            val changed = try {
                switchAddress()
            } catch (e: Exception) {
                DiagnosticLog.log(TAG, "Root 切换异常 ${e.javaClass.simpleName}")
                false
            }
            if (!ended && !cancelled()) {
                if (changed) {
                    DiagnosticLog.log(TAG, "已核验 wlan0 备用网关，使用 47 网段监听")
                    onGateway(AnwSubnet.ALTERNATE)
                    delegate.onReady(AnwSubnet.update(hotspot))
                } else {
                    delegate.onFailed("备用网段启用失败，请检查 OpenHC 的 Root 授权和车机热点")
                }
            }
        }, "OpenHC-AnwSubnet").start()
    }

    private fun active(): Boolean {
        if (ended || cancelled()) return false
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
        return WifiManager::class.java.getMethod("getWifiApState").invoke(wifi) == 13
    }

    private fun hasAddress(ip: String) = NetworkInterface.getByName("wlan0")?.inetAddresses
        ?.toList()?.any { it.hostAddress == ip } == true

    private fun switchAddress(stillOwned: () -> Boolean = { true }): Boolean {
        if (!active() || !hasAddress(AnwSubnet.DEFAULT)) return false
        if (NetworkInterface.getNetworkInterfaces().toList().any { net ->
                net.inetAddresses.toList().any { it.hostAddress?.startsWith("192.168.47.") == true }
            }) return false
        DiagnosticLog.log(TAG, "申请 Root，仅临时修改本次热点网关")
        if (!runGuarded(COMMAND, "热点网关切换", 8000L) {
                stillOwned() && active() && hasAddress(AnwSubnet.DEFAULT)
            }) return false
        if (!active() || !hasAddress(AnwSubnet.ALTERNATE) || hasAddress(AnwSubnet.DEFAULT)) return false
        ServerSocket(0, 1, InetAddress.getByName(AnwSubnet.ALTERNATE)).close()
        return true
    }

    private fun runGuarded(command: String, label: String, timeout: Long, valid: () -> Boolean): Boolean {
        // Never queue the mutation behind a pending SuperSU prompt. The shell needs a live approval byte.
        val proc = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        try {
            val deadline = SystemClock.elapsedRealtime() + timeout
            val input = proc.inputStream
            while (input.available() == 0) {
                if (ended || cancelled() || SystemClock.elapsedRealtime() >= deadline ||
                    runCatching { proc.exitValue() }.isSuccess) return false
                SystemClock.sleep(80)
            }
            if (input.read() != 'R'.code || !valid() || ended || cancelled() ||
                SystemClock.elapsedRealtime() >= deadline) return false
            proc.outputStream.use { it.write("go\n".toByteArray()); it.flush() }
            while (true) {
                val rc = runCatching { proc.exitValue() }.getOrNull()
                if (rc != null) {
                    DiagnosticLog.log(TAG, "$label exit=$rc")
                    return rc == 0
                }
                if (ended || cancelled() || SystemClock.elapsedRealtime() >= deadline) return false
                SystemClock.sleep(60)
            }
        } finally {
            runCatching { proc.outputStream.close() }
            runCatching { proc.inputStream.close() }
            proc.destroy()
        }
    }

    private companion object {
        const val TAG = "OpenHC-AnwSubnet"
        // P350 的 mksh 没有独立 printf。就绪字节不能带换行，收到 go 后才允许改址。
        const val HANDSHAKE = "/system/bin/busybox printf R; read answer && [ \"\$answer\" = go ] && "
        const val RESET_LINK = HANDSHAKE +
            "! busybox pidof hostapd wpa_supplicant dnsmasq >/dev/null && " +
            "v4=\$(ip -4 addr show wlan0) && v6=\$(ip -6 addr show wlan0 scope global) && " +
            "[ -z \"\$v4\$v6\" ] && ip link set wlan0 down"
        const val COMMAND = HANDSHAKE +
            "busybox pidof hostapd >/dev/null && " +
            "ip -4 addr show wlan0 | busybox grep -q 'inet 192[.]168[.]43[.]1/24 ' && " +
            "busybox ifconfig wlan0 192.168.47.1 netmask 255.255.255.0"
    }
}
