package io.github.gcbond.openhc.settings

import android.content.Context
import android.os.Build
import android.util.Log
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.diagnostics.DiagnosticText
import io.github.gcbond.openhc.diagnostics.FlightRecorder
import io.github.gcbond.openhc.diagnostics.SystemSnapshotCollector
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 有界异步日志；故障快照与导出均不占协议、视频或音频线程。 */
object DiagnosticLog {
    const val TAG = "OpenHC-Diag"
    @Volatile private var recorder: FlightRecorder? = null
    @Volatile private var directory: File? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var enabled = true
    @Volatile private var prefix = ""
    fun setVersion(name: String, code: Int) { prefix = "v$name($code) " }
    fun versionPrefix(): String = prefix
    @Synchronized fun init(context: Context) {
        appContext = context.applicationContext
        enabled = try { AppSettings(context).diagnosticLogEnabled } catch (_: RuntimeException) { true }
        if (enabled) ensureRecorder()
    }
    @Synchronized private fun ensureRecorder() {
        if (recorder != null) return
        val app = appContext ?: return
        try {
            val root = File(app.filesDir, "diagnostics")
            directory = root
            val collector = SystemSnapshotCollector(app)
            recorder = FlightRecorder(root, mapOf(
                "appVersion" to BuildConfig.VERSION_NAME, "versionCode" to BuildConfig.VERSION_CODE.toString(),
                "sdk" to Build.VERSION.SDK_INT.toString(), "manufacturer" to Build.MANUFACTURER,
                "model" to Build.MODEL, "display" to Build.DISPLAY,
            ), elapsed = android.os.SystemClock::elapsedRealtime,
                collect = collector::collect, automaticCaptureEnabled = { enabled })
        } catch (e: Exception) { Log.w(TAG, "诊断初始化失败：${e.javaClass.simpleName}") }
    }
    fun setEnabled(value: Boolean) { enabled = value; if (value) ensureRecorder() }
    fun isEnabled(): Boolean = enabled
    fun file(): File? = recorder?.currentFile
    fun location(): String = directory?.absolutePath ?: "没有可写的日志目录"
    fun exportName(): String = "openhc-diagnostics-" + SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date()) + ".zip"
    fun log(tag: String, message: String) { if (enabled) { Log.i(tag, DiagnosticText.redact(prefix + message)); append(tag, message) } }
    fun append(tag: String, message: String) { if (enabled) recorder?.record(tag, prefix + message) }
    fun appendAlways(tag: String, message: String) { ensureRecorder(); recorder?.record(tag, prefix + message, critical = true); recorder?.flush() }
    fun clear() { try { recorder?.clear() } catch (e: Exception) { Log.w(TAG, "清空失败：${e.javaClass.simpleName}") } }
    fun snapshot(): String = try { recorder?.text() ?: "" } catch (_: Exception) { "" }
    fun read(): String = snapshot().ifEmpty { "日志还是空的" }
    fun beginSession(label: String, attributes: Map<String, String> = emptyMap()) { if (enabled) recorder?.beginSession(label, attributes) }
    fun projecting() { if (enabled) recorder?.projecting() }
    fun endSession(reason: String, abnormal: Boolean) { if (enabled) recorder?.endSession(reason, abnormal) }
    fun incident(reason: String) { recorder?.incident(reason) }
    fun exportZip(destination: File): File { ensureRecorder(); return checkNotNull(recorder) { "诊断尚未初始化" }.exportZip(destination) }
}
