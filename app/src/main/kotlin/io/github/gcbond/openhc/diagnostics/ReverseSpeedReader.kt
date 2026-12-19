package io.github.gcbond.openhc.diagnostics

import java.util.concurrent.*

/** Bound the observer's wait even if a Binder call never returns. No retries or replacement threads. */
internal class ReverseSpeedReader(private val read: () -> Sample) {
    data class Sample(val status: String, val raw: Int?, val sourceMs: Long? = null)

    private val executor = ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS, SynchronousQueue<Runnable>()) {
        task -> Thread(task, "OpenHC-SpeedRead").apply { isDaemon = true }
    }

    fun sample(budgetMs: Long): Sample {
        if (budgetMs <= 0) return Sample("timeout", null)
        return try {
            executor.submit(Callable { read() }).get(budgetMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            Sample("timeout", null)
        } catch (_: RejectedExecutionException) {
            Sample("busy", null)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Sample("interrupted", null)
        } catch (_: Exception) {
            Sample("error", null)
        }
    }
}
