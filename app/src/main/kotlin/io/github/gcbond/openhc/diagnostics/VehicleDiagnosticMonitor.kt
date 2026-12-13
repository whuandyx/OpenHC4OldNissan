package io.github.gcbond.openhc.diagnostics

import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 只读前置验证：一个采样线程，阻塞调用不排队、不增开替代线程；不参与画面控制。 */
internal class VehicleDiagnosticMonitor(
    private val read: () -> Map<String, String>,
    private val emit: (String) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val cpuClock: () -> Long = { -1 },
    private val background: () -> Unit = {},
    private val shouldContinue: () -> Boolean = { true },
    private val periodMs: Long = 1_000,
    private val heartbeatMs: Long = 5_000,
    private val timeoutMs: Long = 500,
    private val failureBackoffMs: Long = 30_000,
    private val onSample: (Map<String, String>, Long) -> Unit = { _, _ -> },
) : Closeable {
    private class Reading(val generation: Long, val started: Long, var reported: Boolean = false)
    private val lock = Any()
    private var active = false
    private var closed = false
    private var generation = 0L
    private var reading: Reading? = null
    private var scheduled: ScheduledFuture<*>? = null
    private var nextReadAt = 0L
    private var lastPayload: String? = null
    private var lastLogAt = 0L
    private val timer = ScheduledThreadPoolExecutor(1) { task ->
        Thread({ background(); task.run() }, "OpenHC-VehicleTimer").apply { isDaemon = true }
    }
    private val worker = ThreadPoolExecutor(1, 1, 60, TimeUnit.SECONDS, ArrayBlockingQueue(1), { task ->
        Thread({ background(); task.run() }, "OpenHC-VehicleRead").apply { isDaemon = true }
    }).apply { allowCoreThreadTimeOut(true) }

    init { require(periodMs > 0 && heartbeatMs > 0 && timeoutMs > 0 && failureBackoffMs > 0) }

    fun setActive(value: Boolean) = synchronized(lock) {
        if (closed || active == value) return@synchronized
        active = value; generation++
        scheduled?.cancel(false); scheduled = null; timer.purge()
        nextReadAt = 0; lastPayload = null
        if (value) reading?.reported = false
        safeEmit("vehicle_capture active=$value read_only=true")
        if (value) scheduled = timer.scheduleWithFixedDelay({ tick() }, 0, periodMs, TimeUnit.MILLISECONDS)
    }

    private fun tick() {
        synchronized(lock) {
            if (!active || closed) return
            if (!shouldContinue()) { setActive(false); return }
            val now = clock()
            val inFlight = reading
            if (inFlight != null) {
                if (!inFlight.reported && now - inFlight.started >= timeoutMs) {
                    inFlight.reported = true
                    safeEmit("vehicle_probe status=timeout read_only=true outstanding_ms=${now - inFlight.started} replacement_threads=0")
                }
                return
            }
            if (now < nextReadAt) return
            val job = Reading(generation, now)
            reading = job
            try { worker.execute { sample(job) } }
            catch (_: java.util.concurrent.RejectedExecutionException) {
                reading = null; nextReadAt = now + failureBackoffMs
                safeEmit("vehicle_probe status=worker_unavailable read_only=true")
            }
        }
    }

    private fun sample(job: Reading) {
        synchronized(lock) {
            if (closed || !active || generation != job.generation || !shouldContinue()) {
                if (reading === job) reading = null
                return
            }
        }
        val cpuAt = cpuClock()
        val values = try { read() } catch (error: Exception) {
            mapOf("probe_status" to "error", "error_type" to error.javaClass.simpleName)
        }
        val payload = values.entries.sortedBy { it.key }.take(48).joinToString(" ") {
            "${it.key.replace(KEY_CHARACTERS, "_").take(40)}=${it.value.replace(WHITESPACE, "_").take(180)}"
        }
        val now = clock()
        val cpuEnd = cpuClock()
        val cpuUs = if (cpuAt >= 0 && cpuEnd >= cpuAt) ((cpuEnd - cpuAt) / 1_000).toString() else "unknown"
        synchronized(lock) {
            if (reading === job) reading = null
            if (closed || !active || generation != job.generation) return
            try { onSample(values, job.started) } catch (_: RuntimeException) { }
            val available = listOf("speed_status", "reverse_status", "avm_frame_status", "turn_light_status").any { values[it] == "ok" }
            if (!available) nextReadAt = now + failureBackoffMs
            if (payload != lastPayload || now - lastLogAt >= heartbeatMs) {
                safeEmit("vehicle_probe source=app read_only=true sampled_elapsed_ms=$now sample_duration_ms=${now - job.started} sample_over_budget=${now - job.started >= timeoutMs} sample_cpu_us=$cpuUs $payload")
                lastPayload = payload; lastLogAt = now
            }
        }
    }

    private fun safeEmit(message: String) { try { emit(message) } catch (_: RuntimeException) { } }

    override fun close() = synchronized(lock) {
        if (closed) return@synchronized
        active = false; closed = true; generation++
        scheduled?.cancel(false); scheduled = null
        timer.shutdownNow(); worker.shutdownNow()
    }

    private companion object {
        val KEY_CHARACTERS = Regex("[^a-zA-Z0-9_]")
        val WHITESPACE = Regex("\\s")
    }
}
