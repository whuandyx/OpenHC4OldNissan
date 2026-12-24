package io.github.gcbond.openhc.wireless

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

internal object AnwSubnet {
    const val DEFAULT = "192.168.43.1"
    const val ALTERNATE = "192.168.47.1"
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

/** Only wraps a P350 app-owned hotspot. Stopping its owner removes the temporary wlan0 address. */
internal class AnwSubnetEvents(
    private val app: Context,
    private val delegate: LocalHotspotEvents,
    private val retry: Boolean,
    private val cancelled: () -> Boolean,
    private val onDefault: () -> Unit,
) : LocalHotspotEvents by delegate {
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
        if (!AnwSubnet.eligible(hotspot.interfaceName, hotspot.localIp)) {
            delegate.onReady(hotspot)
            return
        }
        onDefault()
        if (!retry) {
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

    private fun switchAddress(): Boolean {
        if (!active() || !hasAddress(AnwSubnet.DEFAULT)) return false
        if (NetworkInterface.getNetworkInterfaces().toList().any { net ->
                net.inetAddresses.toList().any { it.hostAddress?.startsWith("192.168.47.") == true }
            }) return false
        DiagnosticLog.log(TAG, "申请 Root，仅临时修改本次热点网关")
        // Never queue the mutation behind a pending SuperSU prompt. The shell needs a live approval byte.
        val proc = ProcessBuilder("su", "-c", COMMAND).redirectErrorStream(true).start()
        try {
            val deadline = SystemClock.elapsedRealtime() + 8000
            val input = proc.inputStream
            while (input.available() == 0) {
                if (ended || cancelled() || SystemClock.elapsedRealtime() >= deadline ||
                    runCatching { proc.exitValue() }.isSuccess) return false
                SystemClock.sleep(80)
            }
            if (input.read() != 'R'.code || !active() || !hasAddress(AnwSubnet.DEFAULT)) return false
            proc.outputStream.use { it.write("go\n".toByteArray()); it.flush() }
            while (true) {
                val rc = runCatching { proc.exitValue() }.getOrNull()
                if (rc != null) {
                    DiagnosticLog.log(TAG, "热点网关切换 exit=$rc")
                    if (rc != 0) return false
                    break
                }
                if (ended || cancelled() || SystemClock.elapsedRealtime() >= deadline) return false
                SystemClock.sleep(60)
            }
            if (!active() || !hasAddress(AnwSubnet.ALTERNATE) || hasAddress(AnwSubnet.DEFAULT)) return false
            ServerSocket(0, 1, InetAddress.getByName(AnwSubnet.ALTERNATE)).close()
            return true
        } finally {
            runCatching { proc.outputStream.close() }
            runCatching { proc.inputStream.close() }
            proc.destroy()
        }
    }

    private companion object {
        const val TAG = "OpenHC-AnwSubnet"
        const val COMMAND = "printf R; read answer && [ \"\$answer\" = go ] && " +
            "busybox pidof hostapd >/dev/null && " +
            "ip -4 addr show wlan0 | busybox grep -q 'inet 192[.]168[.]43[.]1/24 ' && " +
            "busybox ifconfig wlan0 192.168.47.1 netmask 255.255.255.0"
    }
}
