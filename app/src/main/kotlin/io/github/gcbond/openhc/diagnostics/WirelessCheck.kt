package io.github.gcbond.openhc.diagnostics

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus
import io.github.gcbond.openhc.platform.wifi.LegacyHotspot
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal object WirelessCheck {
    private const val PACKAGE = "com.anwsdk.service"
    private const val DESCRIPTOR = "$PACKAGE.IAnwPhoneLink"
    // P290 的只读事务表。相同的 Binder 名称不保证其他固件使用相同编号。
    private const val KNOWN = "d93552df725bc282f23cf7c06f19f4354305d5ec4ee3a04705f4879a4e86c53b"
    fun verified(hash: String, descriptor: String?) = hash == KNOWN && descriptor == DESCRIPTOR

    fun power(raw: Int) = when (raw) {
        0 -> "已关"
        1 -> "已开"
        2 -> "正在开启"
        3 -> "正在关闭"
        else -> "未知"
    }

    fun ap(raw: Int) = when (raw) {
        10 -> "正在关闭"
        11 -> "已关"
        12 -> "正在开启"
        13 -> "已开"
        14 -> "启动失败"
        else -> "状态未知"
    }

    private fun yes(value: Boolean) = if (value) "有" else "无"
    private inline fun read(block: () -> String): String = try {
        block()
    } catch (_: SecurityException) {
        "权限不足"
    } catch (e: Exception) {
        "未能读取（${e.javaClass.simpleName}）"
    }

    fun wirelessInterface(name: String) = name.matches(Regex("(wlan|swlan|ap|softap|p2p)[0-9]+|p2p-wlan[0-9]+-[0-9]+"))

    fun interfaces(): List<NetworkInterface> =
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { wirelessInterface(it.name) }

    fun addresses(net: NetworkInterface) = net.inetAddresses.toList().filterIsInstance<Inet4Address>()
        .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun run(app: Context, emit: (String) -> Unit) {
        val pm = app.packageManager
        fun feature(name: String) = read { yes(pm.hasSystemFeature("android.hardware.$name")) }
        emit("蓝牙  ·  经典声明 ${feature("bluetooth")}，BLE 声明 ${feature("bluetooth_le")}")
        emit("标准适配器  " + read {
            when (BluetoothStatus.adapter(app)?.isEnabled) {
                null -> "不可用，无法走标准 RFCOMM"
                true -> "已开，监听能力请另做蓝牙自检"
                false -> "已关"
            }
        })
        emit("Wi-Fi  ·  系统声明 ${feature("wifi")}，直连声明 ${feature("wifi.direct")}")
        emit("无线网络  " + read {
            val wifi = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val state = when (wifi.wifiState) {
                WifiManager.WIFI_STATE_ENABLED -> "已开"
                WifiManager.WIFI_STATE_DISABLED -> "已关"
                WifiManager.WIFI_STATE_ENABLING -> "正在开启"
                WifiManager.WIFI_STATE_DISABLING -> "正在关闭"
                else -> "未知"
            }
            val band = if (Build.VERSION.SDK_INT >= 21) yes(wifi.is5GHzBandSupported) else "API 不支持查询"
            "$state，5 GHz 能力 $band"
        })
        emit("热点  " + read {
            val wifi = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (LegacyHotspot.isLegacy(Build.VERSION.SDK_INT)) {
                "旧版接口 ${yes(LegacyHotspot.available())}，${ap(LegacyHotspot.state(wifi))}"
            } else "系统提供本地热点接口，未尝试开启"
        })
        emit("直连服务  " + read { yes(app.getSystemService(Context.WIFI_P2P_SERVICE) != null) } + "，未尝试建组")
        emit("网卡  " + read {
            interfaces().joinToString("、") {
                val state = if (!it.isUp) "未启用" else if (addresses(it).isEmpty()) "无 IPv4" else "已有 IPv4"
                "${it.name} $state"
            }.ifEmpty { "未发现常见无线网卡" }
        })
        emit("厂商蓝牙  " + read { vendor(app, emit) })
        emit("本次未注册 UUID、收发 RFCOMM 数据或切换 Wi-Fi。")
    }

    private fun vendor(app: Context, emit: (String) -> Unit): String {
        val component = ComponentName(PACKAGE, "$PACKAGE.AnwSdkService")
        val info = try {
            app.packageManager.getServiceInfo(component, 0)
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            return "未发现可用的 AnwSdkService"
        }
        if (info.applicationInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0) {
            return "非预装厂商服务，未绑定"
        }
        if (!info.exported) return "服务未对外开放"
        val digest = MessageDigest.getInstance("SHA-256")
        File(info.applicationInfo.sourceDir).inputStream().use { stream ->
            val bytes = ByteArray(16384)
            while (true) {
                val count = stream.read(bytes)
                if (count < 0) break
                digest.update(bytes, 0, count)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        emit("AnwSdkService  已导出，APK 指纹 ${hash.take(12)}")
        val connected = CountDownLatch(1)
        var service: IBinder? = null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service = binder
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val intent = Intent("$PACKAGE.AnwPhoneLink").setComponent(component)
        try {
            if (!app.bindService(intent, conn, Context.BIND_AUTO_CREATE)) return "绑定失败"
            if (!connected.await(5, TimeUnit.SECONDS)) return "绑定超时"
            val binder = service ?: return "服务未连接"
            if (!verified(hash, binder.interfaceDescriptor)) return "已绑定，接口版本未核实，跳过专用查询"
            emit("厂商服务已绑定  SDK " + read {
                query(binder, 106) { it.readString()?.takeIf { s -> s.matches(Regex("[a-zA-Z0-9._-]{1,40}")) } ?: "未知" }
            })
            val status = read { query(binder, 3) { power(it.readInt()) } }
            fun init(id: Int) = read { query(binder, id) { if (it.readInt() == 0) "未初始化" else "已初始化" } }
            return "$status，SPP ${init(67)}，Socket ${init(233)}"
        } finally {
            try { app.unbindService(conn) } catch (_: IllegalArgumentException) { /* 绑定被拒 */ }
        }
    }

    private fun query(binder: IBinder, id: Int, parse: (Parcel) -> String): String {
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            request.writeInterfaceToken(DESCRIPTOR)
            if (!binder.transact(id, request, reply, 0)) return "接口不支持"
            reply.readException()
            if (reply.dataAvail() < 4) "空响应" else parse(reply)
        } finally {
            request.recycle()
            reply.recycle()
        }
    }
}
