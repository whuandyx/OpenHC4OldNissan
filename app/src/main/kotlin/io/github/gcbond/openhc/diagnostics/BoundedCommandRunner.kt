package io.github.gcbond.openhc.diagnostics

import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** 不依赖 waitFor(timeout) 等新 Android API；输出满后继续排空，超时销毁自己启动的进程。 */
internal class BoundedCommandRunner(private val start: (List<String>) -> Process = {
    ProcessBuilder(it).redirectErrorStream(true).start()
}) {
    data class Result(val status: String, val exitCode: Int?, val elapsedMs: Long, val truncated: Boolean, val output: String)

    fun run(command: List<String>, timeoutMs: Long, maxBytes: Int): Result {
        require(timeoutMs > 0 && maxBytes > 0)
        val at = System.nanoTime()
        val process = try { start(command) } catch (e: Exception) {
            return Result("start_failed", null, 0, false, DiagnosticText.redact("${e.javaClass.simpleName}: ${e.message}"))
        }
        try { process.outputStream.close() } catch (_: Exception) { }
        val output = ByteArrayOutputStream()
        var truncated = false
        val reader = Thread({
            try {
                val data = ByteArray(2048)
                val input = process.inputStream
                while (true) {
                    val n = input.read(data)
                    if (n < 0) break
                    synchronized(output) {
                        val keep = minOf(n, maxBytes - output.size())
                        if (keep > 0) output.write(data, 0, keep)
                        if (keep < n) truncated = true
                    }
                }
            } catch (_: Exception) { }
        }, "OpenHC-DiagnosticCommand").apply { isDaemon = true; start() }
        var exit: Int? = null
        var status = "timeout"
        try {
            while (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - at) < timeoutMs) {
                try { exit = process.exitValue(); status = if (exit == 0) "ok" else "exit_nonzero"; break }
                catch (_: IllegalThreadStateException) { Thread.sleep(20) }
            }
        } catch (_: InterruptedException) { status = "interrupted"; Thread.currentThread().interrupt() }
        finally {
            process.destroy()
            try { reader.join(150) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        return synchronized(output) {
            Result(status, exit, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - at), truncated || reader.isAlive,
                DiagnosticText.redact(String(output.toByteArray(), Charsets.UTF_8)))
        }
    }
}
