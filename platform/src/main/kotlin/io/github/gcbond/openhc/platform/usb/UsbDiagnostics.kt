package io.github.gcbond.openhc.platform.usb

import android.content.Context
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
import io.github.gcbond.openhc.platform.compat.DiagLog
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 仅在等待手机切换时采样；所有文件/命令读取都在后台，不阻塞 USB 会话。 */
internal class UsbDiagnostics(context: Context) {
    private val app = context.applicationContext ?: context
    private val executor = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "OpenHC-UsbDiagnostics").apply { isDaemon = true }
    }
    private var sampling: java.util.concurrent.ScheduledFuture<*>? = null
    private var previous: String? = null
    private var started = false
    private var finished = false
    private val nodeChecks = mutableMapOf<String, String>()

    fun start() {
        if (started || finished || !DiagLog.enabled) return
        started = true
        executor.execute {
            log("开始（usb-system-v3）：API ${Build.VERSION.SDK_INT}，${Build.MANUFACTURER}/${Build.MODEL}，系统 ${Build.VERSION.RELEASE}，版本 ${Build.DISPLAY}")
            log("内核：${read(File("/proc/version"))}")
            log("仅尝试普通应用可读信息；系统日志为空不代表没有 USB 错误。")
            log("当前进程 uid=${android.os.Process.myUid()}；本采样器节点打开仅代表应用权限；实际 root 授权与句柄结果见 ROOT_CHECK / ROOT_OPEN 日志。")
            // 用户进入文件管理器取日志时，老车机可能清掉后台进程；系统方法必须前置核验，不能依赖收尾。
            log("当前 ROM 核验：开始")
            UsbFrameworkProbe.collect().forEach { log("当前 ROM 核验：$it") }
            log("当前 ROM 核验：完成")
        }
        sampling = executor.scheduleWithFixedDelay({ snapshot("采样") }, 0, 1, TimeUnit.SECONDS)
    }

    fun finish(reason: String) {
        if (finished) return
        finished = true
        if (!started) {
            executor.shutdown()
            return
        }
        sampling?.cancel(false)
        executor.execute {
            try {
                snapshot("结束 $reason", force = true)
                command("USB 系统日志", listOf("/system/bin/logcat", "-d", "-v", "time",
                    "UsbHostManager:V", "UsbHostLinux:V", "UsbService:V", "UsbDeviceManager:V", "*:S"))
                command("USB 内核日志", listOf("/system/bin/dmesg"))
                log("采集完成：$reason；随连接日志一起导出。")
            } finally {
                executor.shutdown()
            }
        }
    }

    private fun snapshot(stage: String, force: Boolean = false) {
        if (!DiagLog.enabled) return
        try {
            val manager = app.getSystemService(Context.USB_SERVICE) as? UsbManager
            val android = manager?.deviceList?.values?.sortedBy { it.deviceName }?.joinToString("; ") {
                "${it.deviceName} ${UsbDescriber.summary(it)} permission=${manager.hasPermission(it)}"
            } ?: "USB 服务不可用"
            val root = File("/sys/bus/usb/devices")
            val entries = root.listFiles()
            val kernel = entries?.sortedBy { it.name }?.take(64)?.joinToString("; ") { dir ->
                // 不读 serial、manufacturer、product 等设备标识，只读枚举/接口状态。
                val fields = if (':' in dir.name) INTERFACE_FIELDS else DEVICE_FIELDS
                val values = fields.filter { File(dir, it).exists() }.joinToString(" ") {
                    "$it=${read(File(dir, it))}"
                }
                var nodeInfo = ""
                if (read(File(dir, "idVendor")) in listOf("12d1", "339b")) {
                    val bus = read(File(dir, "busnum")).toIntOrNull()
                    val device = read(File(dir, "devnum")).toIntOrNull()
                    if (bus != null && device != null) {
                        val path = "/dev/bus/usb/%03d/%03d".format(Locale.ROOT, bus, device)
                        val check = nodeChecks.getOrPut(path) {
                            try {
                                // 仅尝试打开并立即关闭；不读取、发送 USB 请求或改变设备状态。
                                ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_WRITE).use { }
                                "可直接读写打开（尚未验证 USB ioctl）"
                            } catch (e: Exception) { "不可直接打开:${e.javaClass.simpleName}:${e.message}" }
                        }
                        nodeInfo = " node=$path $check"
                    }
                }
                "${dir.name}[$values$nodeInfo]"
            } ?: "目录不可读/不存在（受 ROM 权限限制）"
            val text = "Android USB=[$android]\n内核 USB=[$kernel]"
            if (force || text != previous) {
                previous = text
                text.lineSequence().forEach { log("$stage：$it") }
            }
        } catch (e: Exception) {
            val text = "USB 快照读取失败：${e.javaClass.simpleName} ${e.message}"
            if (text != previous) { previous = text; log(text) }
        }
    }

    /** 每条命令最多 3 秒、扫描 256K 字符、保留最后 60 条 USB/权限信息；不调用 su。 */
    private fun command(label: String, args: List<String>) {
        if (!DiagLog.enabled) return
        try {
            val process = ProcessBuilder(args).redirectErrorStream(true).start()
            val lines = ArrayDeque<String>()
            val reader = Thread({
                try {
                    process.inputStream.reader(Charsets.UTF_8).use { input ->
                        val buffer = CharArray(1024)
                        val line = StringBuilder()
                        var total = 0
                        fun keep() {
                            val value = line.toString()
                            line.setLength(0)
                            val lower = value.lowercase(Locale.ROOT)
                            if (KEYWORDS.any { it in lower }) synchronized(lines) {
                                if (lines.size >= 60) lines.removeFirst()
                                lines.addLast(value)
                            }
                        }
                        while (total < 256 * 1024) {
                            val count = input.read(buffer, 0, minOf(buffer.size, 256 * 1024 - total))
                            if (count < 0) break
                            total += count
                            for (i in 0 until count) {
                                if (buffer[i] == '\n') keep()
                                else if (line.length < 600) line.append(buffer[i])
                            }
                        }
                        if (line.isNotEmpty()) keep()
                    }
                } catch (_: Exception) {
                    // 超时销毁进程时读管道会抛异常，保留此前已经读出的内容。
                }
            }, "OpenHC-UsbLogReader").apply { isDaemon = true }
            reader.start()
            try {
                reader.join(3_000)
                val timedOut = reader.isAlive
                process.destroy()
                val output = synchronized(lines) { lines.toList() }
                log("$label：${if (timedOut) "达到 3 秒读取上限" else "读取结束"}，USB/权限相关 ${output.size} 行；可见范围由 ROM 决定")
                output.forEach { log("$label：$it") }
            } finally {
                process.destroy()
            }
        } catch (e: Exception) {
            log("$label 不可用：${e.javaClass.simpleName} ${e.message}")
        }
    }

    private fun log(text: String) = DiagLog.i("OpenHC-UsbSystem", text)

    private fun read(file: File): String = try {
        file.reader(Charsets.UTF_8).use { input ->
            val chars = CharArray(512)
            val count = input.read(chars)
            if (count <= 0) "空" else String(chars, 0, count).trim().replace('\n', ' ')
        }
    } catch (e: Exception) { "不可读:${e.javaClass.simpleName}" }

    private companion object {
        val DEVICE_FIELDS = listOf("idVendor", "idProduct", "bDeviceClass", "bDeviceSubClass", "bDeviceProtocol", "bNumConfigurations",
            "bConfigurationValue", "authorized", "speed", "busnum", "devnum")
        val INTERFACE_FIELDS = listOf("bInterfaceNumber", "bAlternateSetting", "bInterfaceClass",
            "bInterfaceSubClass", "bInterfaceProtocol", "bNumEndpoints")
        val KEYWORDS = listOf("usb", "xhci", "ehci", "ohci", "ncm", "cdc", "permission",
            "denied", "not permitted", "not found", "inaccessible", "failed")
    }
}
