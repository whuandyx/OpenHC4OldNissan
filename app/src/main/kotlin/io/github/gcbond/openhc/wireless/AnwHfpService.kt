package io.github.gcbond.openhc.wireless

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.platform.bluetooth.AnwBluetooth
import io.github.gcbond.openhc.platform.bluetooth.AnwPeer
import io.github.gcbond.openhc.platform.media.CallVolumeGate
import io.github.gcbond.openhc.settings.DiagnosticLog
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** P350 only. A sticky service owns the durable restore obligation, never the RFCOMM socket. */
class AnwHfpService : Service() {
    companion object {
        private const val FILE = "anw_hfp_restore"
        private const val PEER = "phone"
        private const val TAG = "OpenHC-Hfp"
        private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, TAG) }
        @Volatile private var projection: HfpProjection? = null
        @Volatile private var intentional = false
        internal fun intentionalDown() = intentional

        internal fun begin(context: Context, owner: Any, address: String) {
            val peer = AnwPeer.normalize(address) ?: return
            projection = HfpProjection(owner, peer)
            start(context)
        }

        // Only the controller's verified profile query can re-arm a confirmed release.
        internal fun verifiedPhone(context: Context, owner: Any, address: String?) {
            val session = projection ?: return
            if (owner !== session.owner || !session.observe(address)) return
            DiagnosticLog.log(TAG, "projected phone reconnected HFP, recheck when idle")
            start(context)
        }

        internal fun end(context: Context, owner: Any) {
            if (projection?.owner !== owner) return
            projection = null
            start(context)
        }

        internal fun recover(context: Context) {
            if (context.getSharedPreferences(FILE, 0).contains(PEER)) start(context)
        }

        private fun start(context: Context) {
            runCatching { context.startService(Intent(context, AnwHfpService::class.java)) }
                .onFailure { DiagnosticLog.log(TAG, "service unavailable: ${it.javaClass.simpleName}") }
        }
    }

    private val restore = HfpRestore()
    private val prefs by lazy { getSharedPreferences(FILE, 0) }
    @Volatile private var latest = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latest = startId
        val session = projection
        schedule(startId, session, 0, if (session == null) 1800 else 1000)
        return START_STICKY
    }

    override fun onDestroy() {
        latest = -1
        super.onDestroy()
    }

    private fun schedule(id: Int, session: HfpProjection?, step: Int, delay: Long) {
        worker.schedule(task@{
            if (latest != id || session !== projection) return@task
            try {
                reconcile(id, session, step)
            } catch (e: Exception) {
                DiagnosticLog.log(TAG, "profile check failed: ${e.javaClass.simpleName}")
                retry(id, session, step)
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun retry(id: Int, session: HfpProjection?, step: Int) {
        if (latest != id || session !== projection) return
        if (step < (if (session == null || session.wasReleased()) 10 else 4)) {
            schedule(id, session, step + 1, if (step < 3) 2500 else 10000)
        } else {
            DiagnosticLog.log(TAG, "profile busy or unavailable, pending=${prefs.contains(PEER)}")
            if (session == null) {
                // A phone that left the car must be eligible on its next genuine HFP_UP.
                resumeMonitor()
            }
            stopSelfResult(id)
        }
    }

    private fun resumeMonitor() {
        intentional = false
        val app = application as OpenHcApp
        android.os.Handler(mainLooper).post { app.anwMonitor?.foreground() }
    }

    private fun reconcile(id: Int, session: HfpProjection?, step: Int) {
        val saved = prefs.getString(PEER, null)
        if (session == null && saved == null) {
            stopSelfResult(id)
            return
        }
        fun allowed() = latest == id && session === projection && !CallVolumeGate.active()
        if (!allowed()) return retry(id, session, step)
        val bt = AnwBluetooth(applicationContext, "OpenHC-HfpProfile", profileOnly = true)
        try {
            val local = bt.localAddress() ?: return retry(id, session, step)
            val status = bt.hfpStatus()
            val current = if (status == 1) bt.connectedPhoneAddress(local) else null
            if (!allowed()) return retry(id, session, step)
            if (session == null) {
                if (status == 1 && current != null) {
                    DiagnosticLog.log(TAG, if (saved == current) "original HFP restored" else "another phone connected, leave untouched")
                    if (!prefs.edit().remove(PEER).commit()) return retry(id, null, step)
                    resumeMonitor()
                    stopSelfResult(id)
                    return
                }
                if (restore.ready(status, saved, android.os.SystemClock.elapsedRealtime()) &&
                    bt.switchHandsFree(checkNotNull(saved), true, ::allowed)) {
                    restore.requested(android.os.SystemClock.elapsedRealtime())
                    DiagnosticLog.log(TAG, "restore requested")
                }
                return retry(id, null, step)
            }
            if (status == 0 && saved == session.peer) {
                session.observe(null)
                DiagnosticLog.log(TAG, "HFP down, projection retained")
                return // Remain sticky until teardown or process death.
            }
            if (!session.canRelease(current, saved)) {
                if (saved == null) {
                    DiagnosticLog.log(TAG, "no matching HFP, leave untouched")
                    stopSelfResult(id)
                }
                return
            }
            // Write ahead only after all OEM preconditions pass, before issuing transaction 28.
            val issued = bt.switchHandsFree(session.peer, false) {
                session.claim(::allowed) { prefs.edit().putString(PEER, session.peer).commit() }
                    .also { if (it) intentional = true }
            }
            if (issued) {
                DiagnosticLog.log(TAG, "release requested")
                schedule(id, session, step + 1, 1800)
            } else {
                retry(id, session, step)
            }
        } finally {
            bt.close()
        }
    }
}

internal class HfpProjection(val owner: Any, val peer: String) {
    private var sent = false
    private var down = false
    private var releases = 0

    @Synchronized fun wasReleased() = releases > 0

    // Repeated UP/foreground callbacks do not count. Require an intervening verified DOWN.
    // Cap attempts to avoid fighting a persistent OEM reconnect loop.
    @Synchronized fun observe(address: String?): Boolean {
        if (!sent) return false
        if (address == null) down = true
        if (!down || address != peer || releases >= 3) return false
        down = false
        sent = false
        return true
    }

    @Synchronized fun canRelease(current: String?, saved: String?) =
        !sent && current == peer && (saved == null || saved == peer)

    @Synchronized fun claim(allowed: () -> Boolean, persist: () -> Boolean): Boolean {
        if (sent || !allowed() || !persist() || !allowed()) return false
        releases++
        sent = true
        return true
    }
}

internal class HfpRestore {
    private var next = 0L
    fun ready(status: Int, saved: String?, now: Long) =
        saved != null && status == 0 && now >= next

    fun requested(now: Long) { next = now + 10_000L }
}
