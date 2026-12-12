package io.github.gcbond.openhc.diagnostics
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.*
class BoundedCommandRunnerTest {
    private class Fake(private val data: ByteArray, private val exit: Int?) : Process() {
        var destroyed = false
        override fun getInputStream() = ByteArrayInputStream(data)
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor(): Int = exit ?: -1
        override fun exitValue(): Int = exit ?: throw IllegalThreadStateException()
        override fun destroy() { destroyed = true }
    }
    @Test fun outputIsCappedAndFailureReported() {
        val p = Fake("value=7\n".repeat(512).toByteArray(), 3)
        val result = BoundedCommandRunner { p }.run(listOf("fixed"), 200, 128)
        assertEquals("exit_nonzero", result.status); assertEquals(3, result.exitCode)
        assertEquals(128, result.output.length); assertTrue(result.truncated); assertTrue(p.destroyed)
    }
    @Test fun timeoutDestroysOnlyOwnedProcess() {
        val p = Fake(byteArrayOf(), null)
        val result = BoundedCommandRunner { p }.run(listOf("fixed"), 30, 128)
        assertEquals("timeout", result.status); assertTrue(p.destroyed); assertTrue(result.elapsedMs < 1000)
    }
    @Test fun deniedCommandRemainsVisible() {
        val result = BoundedCommandRunner { throw java.io.IOException("denied") }.run(listOf("fixed"), 30, 128)
        assertEquals("start_failed", result.status); assertNull(result.exitCode)
    }
}
