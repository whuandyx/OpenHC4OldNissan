package io.github.gcbond.openhc.ui

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.gcbond.openhc.diagnostics.PhoneLinkCheck
import io.github.gcbond.openhc.diagnostics.WirelessCheck
import io.github.gcbond.openhc.settings.DiagnosticLog
import java.util.concurrent.atomic.AtomicBoolean

internal object WirelessCheckDialog {
    private const val LOG_OFF = "记录连接日志已关闭，本次结果未保存。"
    private val running = AtomicBoolean()
    private const val TAG = "OpenHC-RadioCheck"

    fun show(context: Context, export: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        val dialog = AlertDialog.Builder(context)
            .setTitle("蓝牙与 Wi-Fi 检测")
            .setMessage("正在读取系统状态…")
            .setPositiveButton("关闭", null)
            .setNegativeButton("手机互测", null)
            .setNeutralButton("导出诊断包", null)
            .show()
        val phone = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        val save = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        save.isEnabled = false
        phone.isEnabled = false
        save.setOnClickListener { export() }
        phone.setOnClickListener { showPhone(context) }
        if (!running.compareAndSet(false, true)) {
            dialog.setMessage("上次检测仍在等待系统响应，请稍后再试。")
            return
        }
        val app = context.applicationContext
        val report = mutableListOf<String>()
        fun finish() {
            if (!dialog.isShowing) return
            val enabled = DiagnosticLog.isEnabled()
            if (!enabled && report.lastOrNull() != LOG_OFF) report.add(LOG_OFF)
            dialog.setMessage(report.joinToString("\n"))
            phone.isEnabled = true
            save.isEnabled = enabled
        }
        val timeout = Runnable {
            report.add("系统响应超时，以上为部分结果。")
            finish()
        }
        main.postDelayed(timeout, 12_000)
        dialog.setOnDismissListener { main.removeCallbacks(timeout) }
        Thread({
            fun emit(line: String) {
                DiagnosticLog.log(TAG, line)
                main.post {
                    if (dialog.isShowing) {
                        report.add(line)
                        dialog.setMessage(report.joinToString("\n"))
                    }
                }
            }
            try {
                WirelessCheck.run(app, ::emit)
            } catch (e: Exception) {
                emit("检测中断（${e.javaClass.simpleName}）")
            } finally {
                running.set(false)
                main.removeCallbacks(timeout)
                main.post { finish() }
            }
        }, "OpenHC-RadioCheck").start()
    }

    private fun showPhone(context: Context) {
        val main = Handler(Looper.getMainLooper())
        val dialog = AlertDialog.Builder(context)
            .setTitle("手机互测 · 仅在可信网络使用")
            .setMessage("正在检查无线网卡…")
            .setPositiveButton("关闭", null)
            .show()
        val cancelled = AtomicBoolean()
        val active = java.util.concurrent.atomic.AtomicReference<PhoneLinkCheck?>()
        dialog.setOnDismissListener {
            cancelled.set(true)
            runCatching { active.getAndSet(null)?.close() }
        }
        Thread({
            fun display(message: String) {
                main.post { if (dialog.isShowing) dialog.setMessage(message) }
            }
            val result = try {
                val addresses = WirelessCheck.interfaces().filter { it.isUp }
                    .flatMap { WirelessCheck.addresses(it) }.filter { it.isSiteLocalAddress }
                if (addresses.size != 1) {
                    if (addresses.isEmpty()) "未找到无线局域网地址，请先连接手机热点或同一 Wi-Fi。"
                    else "发现多个无线地址，请只保留一个无线网络后重试。"
                } else {
                    val check = PhoneLinkCheck()
                    active.set(check)
                    if (cancelled.get()) {
                        check.close()
                        return@Thread
                    }
                    val ok = check.test(addresses.single()) { url ->
                        display("手机与车机连接同一网络，在手机浏览器中打开\n\n$url\n\n60 秒后或关闭时停止监听。")
                    }
                    if (ok) "浏览器已回传验证值，当前网络 TCP 双向通信通过。未验证 HiCar 或带宽。"
                    else "未收到有效回传，请检查手机是否在同一网络、是否启用了客户端隔离。"
                }
            } catch (e: Exception) {
                "监听已中止（${e.javaClass.simpleName}）"
            }
            main.post {
                if (dialog.isShowing) {
                    dialog.setMessage(result)
                    DiagnosticLog.log(TAG, "手机互测 $result")
                }
            }
        }, "OpenHC-PhoneCheck").start()
    }
}
