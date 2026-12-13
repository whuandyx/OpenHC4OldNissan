package io.github.gcbond.openhc.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import io.github.gcbond.openhc.OpenHcApp

/** 所有 vendor/ActivityManager 调用均由 VehicleDiagnosticMonitor 的专属后台线程执行。 */
internal class VehicleSignalCollector(context: Context) {
    private val app = context.applicationContext
    private val probe by lazy { VehicleReadOnlyProbe() }
    private var initial = true

    fun read(): Map<String, String> {
        val data = probe.sample().toMutableMap()
        if (initial) { initial = false; data.putAll(VehicleReadOnlyProbe.environmentSnapshot()) }
        data["caller_uid"] = Process.myUid().toString()
        data["speed_unit"] = "unknown"
        data["mcu_sample_age_ms"] = "unknown" // getter读到缓存，不等于MCU刚更新。
        data["interception"] = "not_installed"
        data["threshold_enforced"] = "false"
        data["planned_threshold_kmh"] = "20"
        data["openhc_visible"] = (app as? OpenHcApp)?.uiVisibility?.visible?.toString() ?: "unknown"
        addTopActivity(data)
        return data
    }

    @Suppress("DEPRECATION")
    private fun addTopActivity(data: MutableMap<String, String>) {
        if (Build.VERSION.SDK_INT !in 16..20) { data["top_activity_status"] = "unsupported_sdk"; return }
        try {
            val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val top = manager?.getRunningTasks(1)?.firstOrNull()?.topActivity
            if (top == null) { data["top_activity_status"] = "unavailable"; return }
            data["top_activity_status"] = "ok"
            data["top_package"] = top.packageName
            data["top_activity"] = top.className
            data["top_activity_is_camera"] = (top.packageName == "com.hsae.d531mc.vm").toString()
        } catch (_: SecurityException) { data["top_activity_status"] = "permission_denied" }
        catch (error: RuntimeException) { data["top_activity_status"] = "error_${error.javaClass.simpleName}" }
    }
}
