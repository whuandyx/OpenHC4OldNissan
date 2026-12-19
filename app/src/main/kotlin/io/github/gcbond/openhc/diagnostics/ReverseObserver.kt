package io.github.gcbond.openhc.diagnostics

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import dalvik.system.PathClassLoader
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger

/** NTDA3_P350. No OEM control methods, camera access, or root helper. */
internal class ReverseObserver(private val threshold: () -> Int, private val emit: (String) -> Unit) {
    private val worker = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "OpenHC-ReverseObserver").apply { isDaemon = true }
    }
    private val backend by lazy { VehicleReadOnlyProbe.PlatformBackend() }
    private val speedReader = ReverseSpeedReader {
        val result = backend.getSpeed()
        // P350 IVehicle.getSpeed returns a cached integer without a sample timestamp.
        ReverseSpeedReader.Sample(result.status().wireValue(), result.value())
    }
    private val pending = AtomicInteger()
    private val dropped = AtomicInteger()
    @Volatile private var generation = 0L
    private var wanted = false
    private var detach: (() -> Unit)? = null

    @Synchronized fun enable(value: Boolean) {
        if (wanted == value) return
        wanted = value
        val id = ++generation
        worker.execute {
            disconnect()
            if (value && id == generation) {
                try { connect(id) }
                catch (e: Exception) { failed(e) }
                catch (e: LinkageError) { failed(e) }
            }
        }
    }

    private fun failed(e: Throwable) {
        val cause = e.cause ?: e
        emit("registration_failed error=${cause.javaClass.simpleName} at=${cause.stackTrace.firstOrNull()}")
        disconnect()
    }

    private fun disconnect() {
        val action = detach ?: return
        detach = null
        try { action(); emit("unregistered") }
        catch (e: Exception) { emit("unregister_failed error=${e.javaClass.simpleName}") }
    }

    private fun connect(id: Long) {
        val loader = PathClassLoader("/system/framework/autosdk.jar", javaClass.classLoader)
        val api = loader.loadClass("com.hsae.autosdk.reverse.IReverse")
        val callback = loader.loadClass("com.hsae.autosdk.reverse.IReverseStateCallback")
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "com.hsae.auto.IBINDER_REVERSE") as IBinder
        check(binder.interfaceDescriptor == api.name)
        fun proxy(type: Class<*>, endpoint: IBinder) = loader.loadClass(type.name + "\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, endpoint)
        val service = proxy(api, binder)
        val unregister = api.getMethod("unregisterReverseStateCallback", callback)
        val register = api.getMethod("registerReverseStateCallback", callback)
        val state = ReverseShadow(null)
        val ready = java.util.concurrent.atomic.AtomicBoolean(false)
        val endpoint = object : Binder() {
            // KitKat's queryLocalInterface dereferences the attached descriptor.
            init { attachInterface(null, callback.name) }
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                // P350 IReverseStateCallback has a single one-way boolean method.
                if (code == IBinder.INTERFACE_TRANSACTION) { reply?.writeString(callback.name); return true }
                if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
                data.enforceInterface(callback.name)
                val active = data.readInt() != 0
                val afterSnapshot = ready.get()
                val at = SystemClock.elapsedRealtime()
                if (id != generation) return true
                if (pending.incrementAndGet() > 32) {
                    pending.decrementAndGet()
                    dropped.incrementAndGet()
                    return true
                }
                worker.execute {
                    try {
                        if (id == generation) {
                            val outcome = state.callback(active, afterSnapshot) { measure(at) }
                            if (id == generation) emit("active=$active event_elapsed_ms=$at $outcome dropped=${dropped.get()}")
                        }
                    } finally { pending.decrementAndGet() }
                }
                return true
            }
        }
        val listener = proxy(callback, endpoint)
        detach = { unregister.invoke(service, listener); Unit }
        register.invoke(service, listener)
        if (id != generation) return
        emit("registered uid=${android.os.Process.myUid()} observation_only=true")
        val at = SystemClock.elapsedRealtime()
        val snapshot = backend.getReverseState()
        if (id != generation) return
        ready.set(true)
        val result = state.attach(snapshot.value()) { measure(at, existing = true) }
        if (id == generation) emit("attach active=${snapshot.value()} status=${snapshot.status().wireValue()} $result")
    }

    private fun measure(at: Long, existing: Boolean = false): String {
        val limit = try { threshold() } catch (_: RuntimeException) {
            return if (existing) "reason=settings_error" else "decision=allow_unknown reason=settings_error"
        }
        val start = System.nanoTime()
        val queued = SystemClock.elapsedRealtime() - at
        val result = speedReader.sample(if (queued in 0..499) 500 - queued else 0)
        val us = (System.nanoTime() - start) / 1000
        val now = SystemClock.elapsedRealtime()
        val delay = now - at
        val raw = result.raw
        val stats = "speed_status=${result.status} speed_raw=${raw ?: "unknown"} read_us=$us " +
            "elapsed_ms=$delay threshold_kmh=$limit"
        if (existing) return "$stats mcu_age_ms=unknown"
        val verdict = ReverseShadow.evaluate(raw, result.status, at, now, result.sourceMs, limit)
        return "$stats $verdict speed_only=${ReverseShadow.simulate(raw, delay, limit)} " +
            "synthetic21=${ReverseShadow.simulate(21, 0, limit)}"
    }
}
