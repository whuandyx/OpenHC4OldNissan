package io.github.gcbond.openhc.diagnostics

import android.content.Context
import android.os.Process
import io.github.gcbond.openhc.BuildConfig
import java.io.File
import java.util.Properties

/** 普通应用信息始终可用；root 快照有独立成功凭据，每个命令均记录退出与截断状态。 */
internal class SystemSnapshotCollector(private val context: Context) {
    private val runner = BoundedCommandRunner()
    fun collect(folder: File) {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } catch (_: RuntimeException) { }
        val started = System.nanoTime()
        val rootResult = if (BuildConfig.ROOT_USB_FALLBACK) {
            try {
                val helper = File(context.getDir("root-diagnostics", Context.MODE_PRIVATE), "helper.dex")
                if (!helper.exists() || helper.lastModified() < File(context.applicationInfo.sourceDir).lastModified()) {
                    val temporary = File(helper.parentFile, "helper.dex.part")
                    context.assets.open("root-usb-helper.dex").use { input -> temporary.outputStream().use { input.copyTo(it) } }
                    check(temporary.renameTo(helper)) { "cannot replace diagnostic helper" }
                }
                // 由应用在私有目录创建，helper 只截断写入，避免继承 su 的属主和 umask。
                for (name in listOf("status.properties", "process.txt", "threads.txt")) {
                    File(folder, "root-$name").createNewFile()
                }
                for (label in listOf("vehicle", "window", "vehicle-events", "audio", "audio-flinger", "cpu", "usb", "kernel", "logcat")) {
                    for (ext in listOf("txt", "properties")) File(folder, "root-$label.$ext").createNewFile()
                }
                val command = "CLASSPATH=${quote(helper.absolutePath)} exec /system/bin/app_process /system/bin " +
                    "io.github.gcbond.openhc.root.RootDiagnostics ${quote(folder.absolutePath)} ${Process.myPid()}"
                runner.run(listOf("su", "-c", command), 11_000, 4096)
            } catch (e: Exception) { BoundedCommandRunner.Result("failed", null, 0, false, e.javaClass.simpleName) }
        } else BoundedCommandRunner.Result("disabled", null, 0, false, "root helper disabled in this build")
        save(folder, "app-root-attempt", rootResult)
        val evidence = Properties()
        val status = File(folder, "root-status.properties")
        try {
            if (status.length() > 0) status.inputStream().use { evidence.load(it) }
        } catch (_: java.io.IOException) { evidence.clear() }
        val hasRoot = evidence.getProperty("root") == "true" && evidence.getProperty("uid") == "0"
        Properties().apply {
            setProperty("verifiedRoot", hasRoot.toString())
            setProperty("actualUid", evidence.getProperty("uid") ?: "unknown")
            setProperty("attemptStatus", rootResult.status)
            setProperty("evidencePresent", evidence.isNotEmpty().toString())
        }.also { props -> File(folder, "app-root-verification.properties").outputStream().use { props.store(it, "OpenHC root verification") } }
        io.github.gcbond.openhc.platform.compat.DiagLog.i(
            "OpenHC-Diagnostics",
            "root_verified=${if (hasRoot) 1 else 0} root_uid=${evidence.getProperty("uid") ?: "unknown"} root_attempt=${rootResult.status}",
        )
        File(folder, "app-process.txt").writeText(DiagnosticText.redact(readLimited(File("/proc/self/status"))))
        if (!hasRoot) {
            for ((label, args) in listOf(
                "audio" to listOf("/system/bin/dumpsys", "audio"),
                "audio-flinger" to listOf("/system/bin/dumpsys", "media.audio_flinger"),
                "kernel" to listOf("/system/bin/dmesg"),
            )) {
                if ((System.nanoTime() - started) / 1_000_000 > 12_000) break
                save(folder, "app-$label", runner.run(args, 800, 64 * 1024))
            }
        }
    }
    private fun save(dir: File, name: String, result: BoundedCommandRunner.Result) {
        File(dir, "$name.txt").writeText(result.output.take(64 * 1024))
        val props = Properties().apply {
            setProperty("status", result.status); setProperty("exitCode", result.exitCode?.toString() ?: "unknown")
            setProperty("elapsedMs", result.elapsedMs.toString()); setProperty("truncated", result.truncated.toString())
        }
        File(dir, "$name.properties").outputStream().use { props.store(it, "OpenHC command result") }
    }
    private fun readLimited(file: File): String = try {
        file.inputStream().use { input -> val data = ByteArray(64 * 1024); val n = input.read(data); if (n > 0) String(data, 0, n, Charsets.UTF_8) else "empty" }
    } catch (e: Exception) { "unavailable:${e.javaClass.simpleName}" }
    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
}
