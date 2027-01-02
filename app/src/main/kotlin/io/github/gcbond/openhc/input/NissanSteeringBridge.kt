package io.github.gcbond.openhc.input

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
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
    private val onVoice: () -> Unit,
) : Closeable {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    @Volatile private var serverName: String? = null
    @Volatile private var socket: LocalSocket? = null
    @Volatile private var ready = false
    @Volatile private var worker: Thread? = null
    private val closeRequested = java.util.concurrent.atomic.AtomicBoolean()

    private fun run() {
        var listener: LocalServerSocket? = null
        var connection: LocalSocket? = null
        var child: java.lang.Process? = null
        try {
            if (closed) return
            val helper = File(context.getDir("root-keys", Context.MODE_PRIVATE), "helper.dex")
            context.assets.open("root-usb-helper.dex").use { input ->
                helper.outputStream().use { output -> input.copyTo(output); output.fd.sync() }
            }
            if (closed) return
            val name = "openhc-keys-" + UUID.randomUUID().toString().replace("-", "")
            listener = LocalServerSocket(name)
            serverName = name
            if (closed) return
            val voiceUid = try {
                context.packageManager.getApplicationInfo("com.hsae.voice.adapter", 0).uid
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) { -1 }
            val command = "CLASSPATH=" + quote(helper.absolutePath) +
                " exec /system/bin/app_process /system/bin io.github.gcbond.openhc.root.RootNissanKeys " +
                quote(name) + " " + Process.myUid() + " " + voiceUid
            val started = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            child = started
            Thread({
                try {
                    started.inputStream.bufferedReader().useLines { lines ->
                        lines.take(20).forEach { DiagLog.i(TAG, "日产监听辅助程序：${it.take(256)}") }
                    }
                } catch (_: IOException) { }
            }, "NissanKeyStatus").apply { isDaemon = true; start() }
            main.postDelayed({ if (!closed && !ready) {
                DiagLog.w(TAG, "日产按键监听启动超时，关闭本次监听")
                close()
            } }, 12_000)
            if (closed) return
            val accepted = listener.accept()
            connection = accepted
            socket = accepted
            if (closed) return
            if (accepted.peerCredentials.uid != 0) throw IOException("root peer verification failed")
            // API19 的 LocalSocket JNI 不检查 null FD。由另一线程 close 后再 read 会直接 SIGSEGV，
            // try/catch 捕获不了。只有本 worker 可以碰/关闭连接，用有限读超时观察停止标志。
            accepted.soTimeout = 250
            val input = accepted.inputStream
            val buffer = ByteArray(256)
            val lines = NissanKeyLines()
            while (!closed) {
                val count = try { input.read(buffer) } catch (error: IOException) {
                    if (isLegacySocketReadTimeout(error)) continue
                    throw error
                }
                if (count < 0) break
                for (line in lines.accept(buffer, count)) {
                    if (closed) break
                    if (line.matches(Regex("READY [0-9]+"))) {
                        ready = true
                        DiagLog.i(TAG, "日产方向盘监听已就绪：接收切歌和原厂确认的语音短按，本次连接之前的按键已过滤")
                    } else if (ready && line == "CORE_READY") {
                        DiagLog.i(TAG, "日产原厂按键日志输入流已核验")
                    } else if (ready && line == "VOICE") {
                        main.post { if (!closed) onVoice() }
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
        } finally {
            closed = true
            main.removeCallbacksAndMessages(null)
            // 单一所有者：这里已不在 native read/accept 中，重复取消也不会并发关闭 FD。
            try { connection?.close() } catch (_: IOException) { }
            socket = null
            try { listener?.close() } catch (_: IOException) { }
            serverName = null
            child?.destroy()
            DiagLog.i(TAG, "日产按键监听线程已退出（单线程关闭连接）")
        }
    }

    override fun close() {
        if (!closeRequested.compareAndSet(false, true)) return
        closed = true
        main.removeCallbacksAndMessages(null)
        // 不从调用线程关闭 LocalSocket。accept 没有超时，用独立自连接唤醒，由 owner 清理。
        val name = serverName
        if (socket == null && name != null) Thread({
            try {
                val wake = LocalSocket()
                try { wake.connect(LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT)) }
                finally { try { wake.close() } catch (_: IOException) { } }
            }
            catch (_: IOException) { }
        }, "NissanKeyWake").apply { isDaemon = true; start() }
    }

    /** 仅供设备诊断等待资源释放，不能在主线程调用。 */
    internal fun awaitStopped(timeoutMillis: Long): Boolean {
        val thread = worker ?: return true
        if (Thread.currentThread() === thread) return false
        thread.join(timeoutMillis)
        return !thread.isAlive
    }

    internal val isReady: Boolean get() = ready

    companion object {
        private const val TAG = "OpenHC-Keys"
        private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

        fun start(context: Context, onKey: (Int, Int) -> Unit, onVoice: () -> Unit): NissanSteeringBridge? {
            if (!BuildConfig.ROOT_USB_FALLBACK || Build.VERSION.SDK_INT !in 16..20 ||
                !Build.MANUFACTURER.equals("HSAE", true) || !Build.DISPLAY.startsWith("NTDA3")
            ) return null
            return NissanSteeringBridge(context.applicationContext, onKey, onVoice).also { bridge ->
                DiagLog.i(TAG, "开始日产方向盘监听：root 只读原厂按键事件")
                Thread({ bridge.run() }, "NissanSteering").also { bridge.worker = it }.apply { isDaemon = true; start() }
            }
        }
    }
}
