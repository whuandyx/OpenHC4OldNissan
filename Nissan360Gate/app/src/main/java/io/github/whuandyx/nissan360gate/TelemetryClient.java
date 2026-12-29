package io.github.whuandyx.nissan360gate;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AutoCore-process side: read-only telemetry only. It never changes a vehicle
 * value and never calls back into the original services.
 *
 * The socket is one-way. Heartbeats and UI snapshots let ViewMonitor judge
 * whether its view of gear/turn/speed is still alive.
 */
final class TelemetryClient {
    private static final String TAG = "Nissan360Gate";
    private static final LinkedBlockingQueue<String> QUEUE = new LinkedBlockingQueue<String>(256);
    private static final AtomicLong SEQ = new AtomicLong();
    private static final Object START_LOCK = new Object();
    private static volatile boolean started;
    private static volatile ClassLoader vehicleLoader;
    private static volatile boolean lastConnectFailed;

    private TelemetryClient() {
    }

    static void start(ClassLoader loader) {
        synchronized (START_LOCK) {
            if (started) return;
            vehicleLoader = loader;
            started = true;
        }
        Thread t = new Thread(new Runnable() {
            @Override public void run() { loop(); }
        }, "N360Gate-TelemetryClient");
        t.setDaemon(true);
        t.start();
    }

    /** Called from the after-hook of VehicleManager signal callbacks. */
    static void emit(String kind, int value) {
        enqueue(kind, value, SystemClock.elapsedRealtime());
    }

    private static void enqueue(String kind, int value, long sourceAt) {
        try {
            String line = TelemetryCodec.encode(SEQ.incrementAndGet(), kind, value, sourceAt);
            if (!QUEUE.offer(line)) {
                QUEUE.poll();
                QUEUE.offer(line);
            }
        } catch (Throwable ignored) {
            // a failed telemetry write must never propagate into the original method
        }
    }

    private static void loop() {
        LocalSocket socket = null;
        OutputStream out = null;
        long nextSnapshot = 0L;
        while (true) {
            try {
                if (socket == null) {
                    socket = new LocalSocket();
                    socket.connect(new LocalSocketAddress(GatePaths.SOCKET_NAME));
                    out = socket.getOutputStream();
                    sendSnapshot();
                    nextSnapshot = SystemClock.elapsedRealtime() + 5000L;
                    lastConnectFailed = false;
                    android.util.Log.i(TAG, "telemetry socket connected");
                }
                String line = QUEUE.poll(700L, TimeUnit.MILLISECONDS);
                if (line == null) {
                    line = TelemetryCodec.encode(SEQ.incrementAndGet(), "H", 0, SystemClock.elapsedRealtime());
                }
                out.write((line + "\n").getBytes("UTF-8"));
                out.flush();
                long now = SystemClock.elapsedRealtime();
                if (now >= nextSnapshot) {
                    sendSnapshot();
                    nextSnapshot = now + 5000L;
                }
            } catch (Throwable t) {
                if (!lastConnectFailed) {
                    lastConnectFailed = true;
                    android.util.Log.w(TAG, "telemetry socket unavailable: " + t);
                }
                if (out != null) try { out.close(); } catch (Throwable ignored) { }
                if (socket != null) try { socket.close(); } catch (Throwable ignored) { }
                out = null;
                socket = null;
                try { Thread.sleep(500L); } catch (InterruptedException e) { return; }
            }
        }
    }

    /** Read the current state via the in-process VehicleManager getters (read-only). */
    private static void sendSnapshot() {
        ClassLoader cl = vehicleLoader;
        if (cl == null) return;
        try {
            Class<?> vmClass = cl.loadClass("com.hsae.core.vehicle.VehicleManager");
            Field vmField = vmClass.getDeclaredField("vm");
            vmField.setAccessible(true);
            Object vm = vmField.get(null);
            if (vm == null) return;
            Method gearGetter = vmClass.getMethod("getGearId");
            Method turnGetter = vmClass.getMethod("getTurnLight");
            int gear = ((Integer) gearGetter.invoke(vm)).intValue();
            int turn = ((Integer) turnGetter.invoke(vm)).intValue();
            long now = SystemClock.elapsedRealtime();
            enqueue("G", gear, now);
            enqueue("T", turn, now);
        } catch (Throwable t) {
            android.util.Log.w(TAG, "initial snapshot unavailable: " + t);
        }
    }
}
