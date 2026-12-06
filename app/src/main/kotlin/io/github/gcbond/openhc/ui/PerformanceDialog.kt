package io.github.gcbond.openhc.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.widget.ScrollView
import android.widget.TextView
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.settings.DiagnosticLog
import java.util.Locale

/** 仅打开时采样，每秒更新文字，不重建投屏视图；关闭时移除所有回调。 */
internal class PerformanceDialog(private val activity: Activity, private val snapshot: () -> String) {
    private val handler = Handler(Looper.getMainLooper())
    private val load = ProcessLoadMeter()
    private val text = TextView(activity).apply {
        textSize = 14f
        setPadding(20, 12, 20, 12)
    }
    private var dialog: AlertDialog? = null
    private var lastText = ""
    private val refresh = object : Runnable {
        override fun run() {
            if (dialog?.isShowing != true) return
            val cpu = load.sample(SystemClock.elapsedRealtime(), Process.getElapsedCpuTime())
            val runtime = Runtime.getRuntime()
            val heap = (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)
            lastText = snapshot() + "\n\n应用进程 CPU（单核=100%）：" +
                (cpu?.let { String.format(Locale.US, "%.1f%%", it) } ?: "采样中") +
                String.format(Locale.US, "\nJava 堆已用：%.1f MiB", heap) +
                "\n\n每秒刷新；旧系统无法获取的指标显示未知。当前统计不等于端到端延迟。"
            text.text = lastText
            handler.postDelayed(this, 1000)
        }
    }

    fun show(): PerformanceDialog {
        io.github.gcbond.openhc.audio.AudioPerformanceStore.observing = true
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.performance_title)
            .setView(ScrollView(activity).apply { addView(text) })
            .setPositiveButton(android.R.string.ok) { _, _ -> }
            .setNeutralButton(R.string.performance_record, null)
            .create().also { value ->
                value.setOnDismissListener {
                    handler.removeCallbacksAndMessages(null)
                    io.github.gcbond.openhc.audio.AudioPerformanceStore.observing = false
                    dialog = null
                }
                value.show()
                value.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    if (!DiagnosticLog.isEnabled()) {
                        android.widget.Toast.makeText(activity, R.string.performance_log_disabled, android.widget.Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    DiagnosticLog.log("OpenHC-Performance", lastText)
                    android.widget.Toast.makeText(activity, R.string.performance_recorded, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        refresh.run()
        return this
    }

    fun dismiss() {
        dialog?.dismiss()
        io.github.gcbond.openhc.audio.AudioPerformanceStore.observing = false
        handler.removeCallbacksAndMessages(null)
    }
}

internal class ProcessLoadMeter {
    private var at: Long? = null
    private var cpuAt = 0L
    fun sample(nowMillis: Long, cpuMillis: Long): Double? {
        val before = at
        val value = if (before != null && nowMillis > before && cpuMillis >= cpuAt)
            (cpuMillis - cpuAt).toDouble() * 100 / (nowMillis - before) else null
        at = nowMillis
        cpuAt = cpuMillis
        return value
    }
}
