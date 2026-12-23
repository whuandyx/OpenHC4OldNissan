package io.github.gcbond.openhc.wireless

import android.annotation.SuppressLint
import io.github.gcbond.openhc.platform.bluetooth.AnwPeer
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import io.github.gcbond.openhc.platform.bluetooth.AnwBluetooth
import io.github.gcbond.openhc.settings.DiagnosticLog
import io.github.gcbond.openhc.settings.WirelessPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executors

/** P350 process lifetime, read-only. Scheduling and result publication stay on the main looper. */
internal class AnwPhoneMonitor(private val app: Context, private val prefs: WirelessPreferences,
    private val onVerified: (AnwPeer.Phone?, AnwBluetooth?) -> Boolean,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "OpenHC-AnwHfp").apply { isDaemon = true } }
    private val current = MutableStateFlow(AnwPhoneState(AnwPhoneState.Phase.CHECKING))
    val state: StateFlow<AnwPhoneState> get() = current
    private var registered = false
    private var closed = false
    private var busy = false
    private var generation = 0L
    private var trigger = AnwTrigger.STARTUP
    private var requestedAt = 0L
    private var attempt = 0
    private val query = Runnable { runQuery() }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> request(AnwTrigger.WAKE)
                STATUS -> {
                    val event = runCatching {
                        AnwTrigger.hfp(intent.getIntExtra("Profile", -1), intent.getIntExtra("Value", -1),
                            intent.getIntExtra("Linklost", 0) != 0)
                    }.getOrNull() ?: return
                    request(event)
                }
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag") // API 19 only, sent by the OEM service.
    fun start() {
        try {
            app.registerReceiver(receiver, IntentFilter(STATUS).apply { addAction(Intent.ACTION_SCREEN_ON) })
            registered = true
        } catch (e: RuntimeException) {
            DiagnosticLog.log(TAG, "registerFailed=${e.javaClass.simpleName}")
        }
        request(AnwTrigger.STARTUP)
    }

    fun foreground() {
        if (busy || scheduled) return
        request(AnwTrigger.FOREGROUND)
    }

    private var scheduled = false

    private fun schedule(delay: Long) {
        main.removeCallbacks(query)
        scheduled = true
        main.postDelayed(query, delay)
    }

    private fun request(source: AnwTrigger) {
        if (closed) return
        generation++
        requestedAt = SystemClock.elapsedRealtime()
        trigger = source
        attempt = 0
        DiagnosticLog.log(TAG, "trigger=$source listener=$registered")
        if (busy) return
        if (source.initialDelayMillis == 0L) {
            main.removeCallbacks(query)
            runQuery()
        } else schedule(source.initialDelayMillis)
    }

    private fun runQuery() {
        scheduled = false
        if (closed || busy) return
        busy = true
        val token = generation
        val submittedAt = SystemClock.elapsedRealtime()
        worker.execute {
            var error = ""
            var phone: AnwPeer.Phone? = null
            val bt = AnwBluetooth(app)
            val result = try {
                val local = checkNotNull(bt.localAddress())
                phone = bt.connectedPhoneInfo(local)
                AnwPhoneState.fromQuery(phone?.address, prefs.knownPhones)
            } catch (e: Exception) {
                error = " error=${e.javaClass.simpleName}"
                AnwPhoneState(AnwPhoneState.Phase.UNAVAILABLE)
            }
            val completedAt = SystemClock.elapsedRealtime()
            if (!main.post {
                var transferred = false
                try {
                    busy = false
                    if (closed) return@post
                    // An event arrived during a Binder call. Query once for the latest state.
                    if (token != generation) {
                        schedule(trigger.initialDelayMillis)
                        return@post
                    }
                    current.value = result
                    DiagnosticLog.log(TAG, "boot_ms=$requestedAt source=$trigger attempt=$attempt state=${result.phase} " +
                        "suffix=${result.suffix.ifEmpty { "-" }} known=${result.known}$error " +
                        "trigger_ms=${SystemClock.elapsedRealtime() - requestedAt} query_ms=${completedAt - submittedAt} " +
                        "publish_ms=${SystemClock.elapsedRealtime() - completedAt}")
                    val retry = trigger.retryDelay(result.phase, attempt)
                    if (result.phase == AnwPhoneState.Phase.DISCONNECTED ||
                        (result.phase == AnwPhoneState.Phase.CONNECTED && retry == null)) {
                        transferred = onVerified(phone, bt.takeIf { result.known })
                    }
                    retry?.let {
                        attempt++
                        schedule(it)
                    }
                } finally {
                    if (!transferred) bt.close()
                }
            }) bt.close()
        }
    }

    fun close() {
        closed = true
        main.removeCallbacks(query)
        if (registered) app.unregisterReceiver(receiver)
        worker.shutdown()
    }

    private companion object {
        const val STATUS = "android.bluetooth.anw.action.CONNECT_STATUS"
        const val TAG = "OpenHC-AnwHfp"
    }
}
