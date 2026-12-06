package io.github.gcbond.openhc.platform.usb

import java.io.IOException

/** 老 Android 没有 Process.waitFor(timeout)，主动轮询并限制输出、超时与停止响应。 */
internal class RootCommand private constructor(
    val process: Process, private val output: StringBuilder, private val reader: Thread,
) {
    fun exitCode(): Int? = try { process.exitValue() } catch (_: IllegalThreadStateException) { null }
    fun output(): String = synchronized(output) { output.toString() }
    fun await(timeoutMs: Long, cancelled: () -> Boolean): Int {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            if (cancelled()) throw IOException("操作已取消")
            exitCode()?.let { reader.join(300); return it }
            if (System.nanoTime() >= deadline) throw IOException("命令超时 ${timeoutMs}ms")
            Thread.sleep(50)
        }
    }
    fun close() { process.destroy() }

    companion object {
        fun start(args: List<String>, log: (String) -> Unit): RootCommand {
            val process = ProcessBuilder(args).redirectErrorStream(true).start()
            val text = StringBuilder()
            val reader = Thread({
                try {
                    process.inputStream.reader(Charsets.UTF_8).use { input ->
                        val chars = CharArray(512)
                        val line = StringBuilder()
                        var lines = 0
                        var count: Int
                        while (true) {
                            count = input.read(chars)
                            if (count < 0) break
                            synchronized(text) {
                                if (text.length < 8192) text.append(chars, 0, minOf(count, 8192 - text.length))
                            }
                            for (i in 0 until count) {
                                if (chars[i] == '\n') {
                                    if (lines++ < 40) log("su/helper: $line")
                                    line.setLength(0)
                                } else if (line.length < 512) line.append(chars[i])
                            }
                        }
                        if (line.isNotEmpty() && lines < 40) log("su/helper: $line")
                    }
                } catch (_: Exception) { /* 结束/取消时销毁进程会关闭管道。 */ }
            }, "OpenHC-RootOutput").apply { isDaemon = true }
            reader.start()
            return RootCommand(process, text, reader)
        }

        fun quote(text: String): String = "'" + text.replace("'", "'\\''") + "'"
        fun isRootIdentity(exit: Int, output: String): Boolean =
            exit == 0 && Regex("(?:^|\\s)uid=0(?:[\\s(]|$)").containsMatchIn(output)
    }
}
