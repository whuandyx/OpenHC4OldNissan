package io.github.gcbond.openhc.input

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.platform.compat.DiagLog
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID

/** NTDA3 没有把方向盘键发给普通窗口；通过已有 SuperSU 授权只读原厂按键日志。 */
internal class NissanSteeringBridge private constructor(
    private val context: Context,
    private val onKey: (Int, Int) -> Unit,
) : Closeable {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    @Volatile private var server: LocalServerSocket? = null
    @Volatile private var socket: LocalSocket? = null
    @Volatile private var process: java.lang.Process? = null

    private fun run() {
        try {
            val helper = File(context.getDir("root-keys", Context.MODE_PRIVATE), "helper.dex")
            context.assets.open("root-usb-helper.dex").use { input ->
                helper.outputStream().use { output -> input.copyTo(output); output.fd.sync() }
            }
            if (closed) return
            val name = "openhc-keys-" + UUID.randomUUID().toString().replace("-", "")
            val listener = LocalServerSocket(name)
            server = listener
            if (closed) return
            val command = "CLASSPATH=" + quote(helper.absolutePath) +
                " exec /system/bin/app_process /system/bin io.github.gcbond.openhc.root.RootNissanKeys " +
                quote(name) + " " + Process.myUid()
            val child = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            process = child
            Thread({
                try {
                    child.inputStream.bufferedReader().useLines { lines ->
                        lines.take(20).forEach { DiagLog.i(TAG, "日产监听辅助程序：${it.take(256)}") }
                    }
                } catch (_: IOException) { }
            }, "NissanKeyStatus").apply { isDaemon = true; start() }
            // 超时只关闭本次 socket/进程；从不清除系统 logcat。
            main.postDelayed({ if (!closed && socket == null) {
                DiagLog.w(TAG, "日产按键监听启动超时，关闭本次监听")
                close()
            } }, 12_000)
            if (closed) return
            val connection = listener.accept()
            socket = connection
            if (closed) return
            if (connection.peerCredentials.uid != 0) throw IOException("root peer verification failed")
            var ready = false
            connection.inputStream.bufferedReader(Charsets.US_ASCII).useLines { lines ->
                for (line in lines) {
                    if (closed) break
                    if (line.matches(Regex("READY [0-9]+"))) {
                        ready = true
                        DiagLog.i(TAG, "日产方向盘监听已就绪：仅接收 26/27，本次连接之前的按键已过滤")
                    } else if (ready && line == "CORE_READY") {
                        DiagLog.i(TAG, "日产原厂按键日志输入流已核验")
                    } else if (ready) {
                        val fields = line.split(' ')
                        if (fields.size != 3 || fields[0] != "KEY") continue
                        val code = fields[1].toIntOrNull() ?: continue
                        val action = fields[2].toIntOrNull() ?: continue
                        if (code !in 26..27 || action !in 1..4) continue
                        main.post { if (!closed) onKey(code, action) }
                    }
                }
            }
        } catch (e: Exception) {
            if (!closed) DiagLog.w(TAG, "日产按键监听失败：${e.javaClass.simpleName}: ${e.message}")
        } finally { close() }
    }

    override fun close() {
        closed = true
        try { socket?.close() } catch (_: IOException) { }
        try { server?.close() } catch (_: IOException) { }
        process?.destroy()
    }

    companion object {
        private const val TAG = "OpenHC-Keys"
        private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

        fun start(context: Context, onKey: (Int, Int) -> Unit): NissanSteeringBridge? {
            if (!BuildConfig.ROOT_USB_FALLBACK || Build.VERSION.SDK_INT !in 16..20 ||
                !Build.MANUFACTURER.equals("HSAE", true) || !Build.DISPLAY.startsWith("NTDA3")
            ) return null
            return NissanSteeringBridge(context.applicationContext, onKey).also { bridge ->
                DiagLog.i(TAG, "开始日产方向盘监听：root 只读原厂按键事件")
                Thread({ bridge.run() }, "NissanSteering").apply { isDaemon = true; start() }
            }
        }
    }
}
