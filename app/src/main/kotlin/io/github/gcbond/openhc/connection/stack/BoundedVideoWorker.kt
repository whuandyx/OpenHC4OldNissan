package io.github.gcbond.openhc.connection.stack

import java.io.Closeable
import java.util.ArrayDeque

/** 独立的串行视频处理线程。容量包含正在处理的数据，不在生产线程上等待、不丢加密字节。 */
internal class BoundedVideoWorker(
    name: String,
    private val maxBytes: Int = 2 * 1024 * 1024,
    private val maxTasks: Int = 256,
    private val onUnexpectedFailure: (Throwable) -> Unit = {},
) : Closeable {
    private class Task(val bytes: Int, val work: () -> Unit, val done: (Exception?) -> Unit)
    private val lock = Object()
    private val tasks = ArrayDeque<Task>()
    private var closed = false
    private var bytes = 0
    private var count = 0
    private var processed = 0L
    private var maxWaitMs = 0L
    private var maxWorkMs = 0L
    @Volatile var failure: Throwable? = null
        private set
    private val thread = Thread({
        try { loop() }
        catch (t: Throwable) {
            failure = t
            close()
            // 故障通知本身也不能令队列保持打开、继续吞入无人处理的数据。
            try { onUnexpectedFailure(t) } catch (_: Throwable) { }
        } finally {
            close()
            synchronized(lock) { bytes = 0; count = 0 }
        }
    }, name).apply { isDaemon = true; start() }

    val isTerminated: Boolean get() = !thread.isAlive

    fun offer(size: Int, work: () -> Unit, done: (Exception?) -> Unit): Boolean = synchronized(lock) {
        require(size >= 0)
        if (closed || size > maxBytes - bytes || count >= maxTasks) return false
        val enqueuedAt = System.nanoTime()
        tasks.addLast(Task(size, {
            synchronized(lock) { maxWaitMs = maxOf(maxWaitMs, (System.nanoTime() - enqueuedAt) / 1_000_000) }
            work()
        }, done))
        bytes += size
        count++
        lock.notifyAll()
        true
    }

    fun diagnostic(): String = synchronized(lock) {
        "视频解包线程：待处理 $count 块/$bytes 字节，已处理 $processed 块，" +
            "排队最大 ${maxWaitMs}ms，工作最大 ${maxWorkMs}ms"
    }

    /** EOF 排在已经收到的视频字节之后；不携带数据，允许一个关闭屏障越过数据容量限制。 */
    fun fence(done: () -> Unit): Boolean = synchronized(lock) {
        if (closed) return false
        tasks.addLast(Task(0, {}, { done() }))
        count++
        lock.notifyAll()
        true
    }

    private fun loop() {
        while (true) {
            val task = synchronized(lock) {
                while (!closed && tasks.isEmpty()) lock.wait()
                if (closed) return
                tasks.removeFirst()
            }
            val started = System.nanoTime()
            val error = try { task.work(); null } catch (e: Exception) { e }
            if (error != null) failure = error
            val deliver = synchronized(lock) {
                bytes -= task.bytes
                count--
                processed++
                maxWorkMs = maxOf(maxWorkMs, (System.nanoTime() - started) / 1_000_000)
                !closed
            }
            if (deliver) task.done(error)
            if (error != null) { close(); return }
        }
    }

    override fun close() = synchronized(lock) {
        closed = true
        for (task in tasks) { bytes -= task.bytes; count-- }
        tasks.clear()
        lock.notifyAll()
    }

    fun awaitReleased(millis: Long): Boolean {
        if (Thread.currentThread() === thread) return false
        if (millis > 0) thread.join(millis)
        return isTerminated
    }
}
