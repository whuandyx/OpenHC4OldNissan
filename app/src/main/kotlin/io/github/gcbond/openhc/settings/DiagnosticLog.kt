package io.github.gcbond.openhc.settings

import android.content.Context
import android.os.Build
import android.util.Log
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.diagnostics.DiagnosticText
import io.github.gcbond.openhc.diagnostics.FlightRecorder
import io.github.gcbond.openhc.diagnostics.SystemSnapshotCollector
import io.github.gcbond.openhc.diagnostics.VehicleDiagnosticMonitor
import io.github.gcbond.openhc.diagnostics.VehicleSignalCollector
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
    @Volatile private var projectionActive = false
    @Volatile private var vehicleCaptureEnabled = true
    @Volatile private var manualVehicleUntil = 0L
    private var shadowUntil = 0L
    private var observer: io.github.gcbond.openhc.diagnostics.ReverseObserver? = null
    private val finishShadow = Runnable { updateVehicleCapture() }

    @Synchronized fun toggleShadow(): Boolean {
        if (!enabled) return false
        val now = android.os.SystemClock.elapsedRealtime()
        shadowUntil = if (shadowUntil > now) 0 else now + 180_000
        vehicleCheckHandler.removeCallbacks(finishShadow)
        if (shadowUntil > now) vehicleCheckHandler.postDelayed(finishShadow, 180_050)
        updateVehicleCapture()
        return shadowUntil > now
    }

    private var vehicleMonitor: VehicleDiagnosticMonitor? = null
    @Volatile private var vehicleSpeedReading: io.github.gcbond.openhc.diagnostics.VehicleSpeedReading? = null
    private val vehicleCheckHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val finishVehicleCheck = Runnable { updateVehicleCapture() }
    fun setVersion(name: String, code: Int) { prefix = "v$name($code) " }
    fun versionPrefix(): String = prefix
    @Synchronized fun init(context: Context) {
        appContext = context.applicationContext
        enabled = try { AppSettings(context).diagnosticLogEnabled } catch (_: RuntimeException) { true }
        vehicleCaptureEnabled = try { AppSettings(context).vehicleDiagnosticEnabled } catch (_: RuntimeException) { true }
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
    fun setEnabled(value: Boolean) {
        enabled = value
        if (value) ensureRecorder() else { manualVehicleUntil = 0; shadowUntil = 0 }
        updateVehicleCapture()
    }
    fun isEnabled(): Boolean = enabled
    fun setVehicleCaptureEnabled(value: Boolean) { vehicleCaptureEnabled = value; updateVehicleCapture() }
    fun file(): File? = recorder?.currentFile
    fun location(): String = directory?.absolutePath ?: "没有可写的日志目录"
    fun exportName(): String = "openhc-diagnostics-" + SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date()) + ".zip"
    fun log(tag: String, message: String) { if (enabled) { Log.i(tag, DiagnosticText.redact(prefix + message)); append(tag, message) } }
    fun append(tag: String, message: String) { if (enabled) recorder?.record(tag, prefix + message) }
    fun appendAlways(tag: String, message: String) { ensureRecorder(); recorder?.record(tag, prefix + message, critical = true); recorder?.flush() }
    fun clear() { try { recorder?.clear() } catch (e: Exception) { Log.w(TAG, "清空失败：${e.javaClass.simpleName}") } }
    fun snapshot(): String = try { recorder?.text() ?: "" } catch (_: Exception) { "" }
    fun read(): String = snapshot().ifEmpty { "日志还是空的" }
    @Synchronized fun beginSession(label: String, attributes: Map<String, String> = emptyMap()) {
        projectionActive = false; vehicleMonitor?.setActive(false)
        if (enabled) recorder?.beginSession(label, attributes)
        updateVehicleCapture()
    }
    fun audioProgress() { if (enabled) recorder?.audioProgress() }
    fun projecting() { if (enabled) recorder?.projecting(); projectionActive = true; updateVehicleCapture() }
    fun endSession(reason: String, abnormal: Boolean) {
        projectionActive = false; updateVehicleCapture()
        if (enabled) recorder?.endSession(reason, abnormal)
    }
    fun incident(reason: String) { recorder?.incident(reason) }
    fun exportZip(destination: File): File { ensureRecorder(); return checkNotNull(recorder) { "诊断尚未初始化" }.exportZip(destination) }

    /** 手动两分钟车辆实验；覆盖360遮挡及投屏断开，完成后再导出。 */
    fun verifyVehicleSignals() {
        if (!enabled) return
        startVehicleSpeedPreview()
        appContext?.let { context ->
            if (BuildConfig.ROOT_USB_FALLBACK && Build.VERSION.SDK_INT in 16..20)
                io.github.gcbond.openhc.diagnostics.VehicleEventCapture.start(context, { enabled }) {
                    recorder?.record("OpenHC-VehicleEvents", prefix + it)
                }
        }
        incident("vehicle_readonly_check")
    }

    /** Reuses the ordinary background probe. Opening a speed display never starts su. */
    fun startVehicleSpeedPreview() {
        if (!enabled) return
        manualVehicleUntil = android.os.SystemClock.elapsedRealtime() + 125_000
        updateVehicleCapture()
        vehicleCheckHandler.removeCallbacks(finishVehicleCheck)
        vehicleCheckHandler.postDelayed(finishVehicleCheck, 125_050)
    }

    fun vehicleSpeedDisplay(): String {
        if (!enabled) return "请先开启记录连接日志"
        return vehicleSpeedReading?.display(android.os.SystemClock.elapsedRealtime())
            ?: "等待车速读取…\n\n原始值，非已确认 km/h\n每秒读取一次；未连接HiCar也可使用。"
    }

    @Synchronized private fun updateVehicleCapture() {
        val wanted = ((projectionActive && vehicleCaptureEnabled) || android.os.SystemClock.elapsedRealtime() < manualVehicleUntil) && enabled &&
            BuildConfig.ROOT_USB_FALLBACK && Build.VERSION.SDK_INT in 16..20
        val observe = enabled && BuildConfig.ROOT_USB_FALLBACK && Build.VERSION.SDK_INT == 19 &&
            (android.os.SystemClock.elapsedRealtime() < shadowUntil || (projectionActive && vehicleCaptureEnabled))
        if (observe && observer == null) observer = io.github.gcbond.openhc.diagnostics.ReverseObserver(
            threshold = { appContext?.let { AppSettings(it).reverseThreshold } ?: 20 }
        ) {
            if (enabled) recorder?.record("OpenHC-ReverseShadow", prefix + it)
        }
        observer?.enable(observe)
        if (wanted && vehicleMonitor == null) {
            val context = appContext ?: return
            val collector = VehicleSignalCollector(context)
            vehicleMonitor = VehicleDiagnosticMonitor(
                read = collector::read,
                onSample = { values, at -> vehicleSpeedReading = io.github.gcbond.openhc.diagnostics.VehicleSpeedReading.from(values, at) },
                emit = { if (enabled) recorder?.record("OpenHC-VehicleProbe", prefix + it) },
                clock = android.os.SystemClock::elapsedRealtime,
                cpuClock = { try { android.os.Debug.threadCpuTimeNanos() } catch (_: RuntimeException) { -1 } },
                background = { try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) } catch (_: RuntimeException) { } },
                shouldContinue = { enabled && ((projectionActive && vehicleCaptureEnabled) || android.os.SystemClock.elapsedRealtime() < manualVehicleUntil) },
            )
        }
        vehicleMonitor?.setActive(wanted)
    }
}
