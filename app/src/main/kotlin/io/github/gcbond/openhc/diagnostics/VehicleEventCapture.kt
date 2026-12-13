package io.github.gcbond.openhc.diagnostics

import android.content.Context
import android.os.Process
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit two-minute experiment only; no automatic root polling during normal projection. */
internal object VehicleEventCapture {
    private val running = AtomicBoolean(false)

    fun start(context: Context, enabled: () -> Boolean, emit: (String) -> Unit) {
        if (!running.compareAndSet(false, true)) return
        val app = context.applicationContext
        Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                if (!enabled()) return@Thread
                emit("vehicle_event_capture state=starting duration_s=120 results_after_completion=true")
                // Dedicated directory avoids racing the incident helper extraction.
                val helper = File(app.getDir("vehicle-events", Context.MODE_PRIVATE), "helper.dex")
                app.assets.open("root-usb-helper.dex").use { input -> helper.outputStream().use { input.copyTo(it) } }
                val command = "CLASSPATH=${quote(helper.absolutePath)} exec /system/bin/app_process /system/bin " +
                    "io.github.gcbond.openhc.root.RootVehicleEvents"
                val result = BoundedCommandRunner().run(listOf("su", "-c", command), 123_000, 64 * 1024)
                if (enabled()) {
                    // Never forward arbitrary su/app_process error text or unfiltered vendor messages.
                    result.output.lineSequence().filter { it.startsWith("wall=") ||
                        it.matches(Regex("capture_(uid|matched_events)=[0-9]+|capture_truncated=true"))
                    }.forEach { emit("vehicle_source $it") }
                    emit("vehicle_event_capture state=completed status=${result.status} truncated=${result.truncated} elapsed_ms=${result.elapsedMs}")
                }
            } catch (e: Exception) {
                if (enabled()) emit("vehicle_event_capture state=failed error=${e.javaClass.simpleName}")
            } finally { running.set(false) }
        }, "OpenHC-VehicleEvents").apply { isDaemon = true; start() }
    }

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
}
