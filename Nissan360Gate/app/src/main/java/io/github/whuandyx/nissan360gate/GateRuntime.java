package io.github.whuandyx.nissan360gate;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicLong;

import dalvik.system.PathClassLoader;
import io.github.whuandyx.nissan360gate.core.GateConfig;
import io.github.whuandyx.nissan360gate.core.GateEngine;

/**
 * ViewMonitor-process side of the standalone gate. It owns the state machine,
 * receives read-only telemetry from AutoCore, reads the app's shared config,
 * and writes a text status for the app's health page.
 *
 * No car state is modified here.
 */
public final class GateRuntime {
    private static final String TAG = "Nissan360Gate";
    public static final GateRuntime INSTANCE = new GateRuntime();

    private final GateEngine engine = new GateEngine();
    private final AtomicLong suppressedAttempts = new AtomicLong();
    private ClassLoader targetLoader;

    private volatile boolean started;
    private volatile boolean faulted;
    private volatile String faultDetail = "";
    private volatile boolean hookInstalled;
    private volatile String hookDetail = "not_installed";
    private volatile String initialNote = "not_attempted";
    private volatile boolean activityResumed;
    private volatile String lastLoggedReason = "";

    private GateRuntime() {
    }

    /** Called by the Xposed hook after the ViewMonitor hooks were registered. */
    public void setHookResult(boolean ok, String detail) {
        this.hookInstalled = ok;
        this.hookDetail = detail == null ? "" : detail;
        if (!ok) markFault("hook_failed:" + hookDetail);
    }

    public void setFaulted(String detail) {
        markFault(detail);
    }

    public void markFault(String detail) {
        this.faulted = true;
        this.faultDetail = detail == null ? "" : detail;
        long now = SystemClock.elapsedRealtime();
        engine.onGateMiss(now); // release any blocked episode; fail open
        appendLog(now + " fault " + this.faultDetail);
    }

    /** Starts the config reload, initial-signal probe, telemetry server and status writer once. */
    public synchronized void start(ClassLoader loader) {
        if (started) return;
        started = true;
        targetLoader = loader;
        reloadConfig();
        probeInitialSignal(loader);
        startDaemon("N360Gate-telemetry", new Runnable() {
            @Override public void run() { serveTelemetry(); }
        });
        startDaemon("N360Gate-status", new Runnable() {
            @Override public void run() { statusLoop(); }
        });
        appendLog(SystemClock.elapsedRealtime() + " runtime_started hook=" + hookDetail +
                " " + initialNote);
    }

    public boolean isStarted() { return started; }
    public boolean isFaulted() { return faulted; }

    /**
     * Hook after ReverseSignalService.setRvmReverseState(boolean).
     * The original setter has already stored its value; our own episode state
     * is separate and never writes the original field.
     */
    public void onSignal(boolean on) {
        long now = SystemClock.elapsedRealtime();
        synchronized (engine) {
            engine.onSignal(on, now);
        }
        if (on) {
            String r = engine.getReason();
            appendLog(now + " signal=true episode=" + engine.getEpisode() + " reason=" + r);
        } else {
            appendLog(now + " signal=false episode=" + engine.getEpisode());
        }
    }

    /** Hook before startRvmActivity / restart broadcast. True means skip original. */
    public boolean shouldBlock(long now) {
        if (faulted) return false;
        boolean b = engine.shouldBlock(now);
        if (b) suppressedAttempts.incrementAndGet();
        return b;
    }

    /** Hook before WindowActivity.addWindowView reached while blocked: entry gate missed. */
    public void onGateMiss(long now) {
        engine.onGateMiss(now);
        appendLog(now + " gate_miss reason=" + engine.getReason());
    }

    /** DEBUG harness only: evidence is usable for the next test signal right now. */
    public boolean isDebugEvidenceFresh() {
        long now = SystemClock.elapsedRealtime();
        return !faulted && engine.isSpeedFresh(now) && engine.isLinkAlive(now)
                && engine.getGear() >= 1 && engine.getGear() <= 7 && engine.getTurn() > 0;
    }

    public void onTelemetry(TelemetryCodec.Decoded d, long receivedAt) {
        engine.onTelemetry(d.seq, d.kind, d.value, d.sourceAt, receivedAt);
    }

    private void probeInitialSignal(ClassLoader loader) {
        try {
            ClassLoader sdk = new PathClassLoader("/system/framework/autosdk.jar", loader);
            Class<?> rc = sdk.loadClass("com.hsae.autosdk.reverse.Reverse");
            Object instance = rc.getMethod("getInstance").invoke(null);
            Object value = rc.getMethod("getReverseState").invoke(instance);
            if (value instanceof Boolean) {
                boolean active = (Boolean) value;
                engine.initializeSignal(active, SystemClock.elapsedRealtime());
                initialNote = active ? "active" : "inactive";
            } else {
                initialNote = "unknown_type";
            }
        } catch (Throwable t) {
            initialNote = "unknown:" + t.getClass().getSimpleName();
            Log.w(TAG, "initial reverse state read failed", t);
        }
    }

    private void reloadConfig() {
        String text = GateFiles.readText(GatePaths.CONFIG);
        GateConfig c = text == null ? GateConfig.defaults() : GateConfig.parse(text);
        engine.setConfig(c);
        long now = SystemClock.elapsedRealtime();
        engine.shouldBlock(now); // config change can release an episode (fail-open)
    }

    private void statusLoop() {
        while (true) {
            try {
                Thread.sleep(1000L);
                reloadConfig();
                long now = SystemClock.elapsedRealtime();
                activityResumed = readActivityResumed();
                String status = buildStatus(now);
                if (!GateFiles.writeText(GatePaths.STATUS, status)) {
                    Log.w(TAG, "cannot write status " + GatePaths.STATUS);
                }
                String r = engine.getReason();
                if (!r.equals(lastLoggedReason)) {
                    lastLoggedReason = r;
                    appendLog(now + " decision reason=" + r + " blocked=" + engine.isBlocked() +
                            " episode=" + engine.getEpisode() + " suppressed=" + suppressedAttempts.get());
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                Log.w(TAG, "status loop error", t);
                try { Thread.sleep(1000L); } catch (InterruptedException e) { return; }
            }
        }
    }

    private boolean readActivityResumed() {
        try {
            Class<?> wc = Class.forName("com.hsae.d531mc.vm.WindowActivity", false, targetLoader);
            Field f = wc.getDeclaredField("isActivityResumed");
            f.setAccessible(true);
            return f.getBoolean(null);
        } catch (Throwable t) {
            return false;
        }
    }

    private String buildStatus(long now) {
        GateConfig c = engine.getConfig();
        long linkLast = engine.getLinkLast();
        long speedAt = engine.getSpeedAt();
        long gearAt = engine.getGearAt();
        long turnAt = engine.getTurnAt();
        StringBuilder sb = new StringBuilder(1024);
        sb.append("version=").append(1).append('\n');
        sb.append("updated_elapsed=").append(now).append('\n');
        sb.append("hook_loaded=").append(hookInstalled ? "1" : "0").append('\n');
        sb.append("hook_detail=").append(hookDetail).append('\n');
        sb.append("initial_state=").append(initialNote).append('\n');
        sb.append("faulted=").append(faulted ? "1" : "0").append('\n');
        sb.append("fault_detail=").append(faultDetail).append('\n');
        sb.append("mode=").append(c.mode).append('\n');
        sb.append("threshold_kmh=").append(c.thresholdKmh).append('\n');
        sb.append("speed_calibrated=").append(c.speedCalibrated ? "1" : "0").append('\n');
        sb.append("signal_state=").append(engine.getSignal()).append('\n');
        sb.append("blocked=").append(engine.isBlocked() ? "1" : "0").append('\n');
        sb.append("reason=").append(engine.getReason()).append('\n');
        sb.append("episode=").append(engine.getEpisode()).append('\n');
        sb.append("episode_start=").append(engine.getEpisodeStart()).append('\n');
        sb.append("decisions=").append(engine.getDecisionCount()).append('\n');
        sb.append("blocks=").append(engine.getBlockCount()).append('\n');
        sb.append("gate_misses=").append(engine.getGateMisses()).append('\n');
        sb.append("suppressed_attempts=").append(suppressedAttempts.get()).append('\n');
        sb.append("link_alive=").append(engine.isLinkAlive(now) ? "1" : "0").append('\n');
        sb.append("link_age_ms=").append(linkLast < 0 ? -1 : now - linkLast).append('\n');
        sb.append("speed_raw=").append(engine.getSpeedRaw()).append('\n');
        sb.append("speed_age_ms=").append(speedAt < 0 ? -1 : now - speedAt).append('\n');
        sb.append("speed_fresh=").append(engine.isSpeedFresh(now) ? "1" : "0").append('\n');
        sb.append("gear=").append(engine.getGear()).append('\n');
        sb.append("gear_age_ms=").append(gearAt < 0 ? -1 : now - gearAt).append('\n');
        sb.append("turn=").append(engine.getTurn()).append('\n');
        sb.append("turn_age_ms=").append(turnAt < 0 ? -1 : now - turnAt).append('\n');
        sb.append("activity_resumed=").append(activityResumed ? "1" : "0").append('\n');
        return sb.toString();
    }

    private void appendLog(String line) {
        GateFiles.appendText(GatePaths.LOG, line + "\n");
    }

    private void serveTelemetry() {
        LocalServerSocket server = null;
        while (true) {
            try {
                server = new LocalServerSocket(GatePaths.SOCKET_NAME);
                break;
            } catch (Throwable t) {
                Log.w(TAG, "cannot bind telemetry socket, retrying", t);
                try { Thread.sleep(1000L); } catch (InterruptedException e) { return; }
            }
        }
        while (true) {
            LocalSocket socket = null;
            BufferedReader reader = null;
            try {
                socket = server.accept();
                reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), "UTF-8"));
                String line;
                while ((line = reader.readLine()) != null) {
                    TelemetryCodec.Decoded d = TelemetryCodec.decode(line);
                    if (d != null) onTelemetry(d, SystemClock.elapsedRealtime());
                }
            } catch (Throwable t) {
                Log.w(TAG, "telemetry read failed", t);
            } finally {
                if (reader != null) try { reader.close(); } catch (Throwable ignored) { }
                if (socket != null) try { socket.close(); } catch (Throwable ignored) { }
            }
            try { Thread.sleep(200L); } catch (InterruptedException e) { return; }
        }
    }

    private static void startDaemon(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }
}
