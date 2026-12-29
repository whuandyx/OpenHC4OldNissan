package io.github.whuandyx.nissan360gate;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * DEBUG-BUILD ONLY test harness for the QEMU validation image. It reads
 * /data/local/tmp/nissan360gate/testcmd and calls the real in-process methods
 * so that the actual Xposed hooks and telemetry path are exercised.
 * Release builds never call start() (BuildConfig.DEBUG guard at call sites).
 */
final class DebugInjector {
    private static final String TAG = "Nissan360Gate";
    private static final String TESTCMD = GatePaths.DIR + "/testcmd";
    private static volatile Object reverseService;
    private static volatile boolean started;

    private DebugInjector() {
    }

    static void setReverseService(Object service) {
        reverseService = service;
    }

    static synchronized void start(ClassLoader loader, boolean viewMonitor) {
        if (started) return;
        started = true;
        final ClassLoader cl = loader;
        final boolean vm = viewMonitor;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                String last = null;
                while (true) {
                    try {
                        Thread.sleep(500L);
                        String text = GateFiles.readText(TESTCMD);
                        if (text == null) { last = null; continue; }
                        if (text.equals(last)) continue;
                        last = text;
                        for (String raw : text.split("\\r?\\n")) {
                            String line = raw.trim();
                            if (line.length() == 0) continue;
                            try {
                                if (vm) applyViewMonitor(line, cl);
                                else applyAutoCore(line, cl);
                            } catch (Throwable t) {
                                Log.w(TAG, "testcmd " + line + " failed: " + t);
                            }
                        }
                    } catch (InterruptedException e) {
                        return;
                    } catch (Throwable t) {
                        Log.w(TAG, "testcmd loop error", t);
                    }
                }
            }
        }, "N360Gate-debuginjector");
        t.setDaemon(true);
        t.start();
    }

    private static void applyViewMonitor(String line, ClassLoader loader) throws Exception {
        if (!line.startsWith("signal=")) return;
        final boolean on = "1".equals(line.substring("signal=".length()).trim());
        // Wait until the auto-injected telemetry has reached the gate runtime, then
        // dispatch to the real client-side listener list (ReverseService + ReverseActivity).
        long deadline = System.currentTimeMillis() + 1500L;
        while (!GateRuntime.INSTANCE.isDebugEvidenceFresh() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        Class<?> rc = loader.loadClass("com.hsae.autosdk.reverse.Reverse");
        Object inst = rc.getMethod("getInstance").invoke(null);
        Field f = rc.getDeclaredField("mReverseStateObservers");
        f.setAccessible(true);
        Object raw = f.get(inst);
        if (!(raw instanceof List)) throw new IllegalStateException("observers unavailable");
        List<?> copy = new ArrayList<Object>((List<?>) raw);
        for (Object listener : copy) {
            Method m = listener.getClass().getMethod("onReverseStateChanged", boolean.class);
            m.invoke(listener, Boolean.valueOf(on));
        }
        Log.i(TAG, "testcmd signal=" + on + " observers=" + copy.size() +
                " evidenceFresh=" + GateRuntime.INSTANCE.isDebugEvidenceFresh());
    }

    private static void applyAutoCore(String line, ClassLoader loader) throws Exception {
        if (line.startsWith("pause=")) {
            Thread.sleep(Long.parseLong(line.substring("pause=".length()).trim()));
            return;
        }
        String kind;
        if (line.startsWith("gear=")) kind = "G";
        else if (line.startsWith("turn=")) kind = "T";
        else if (line.startsWith("speed=")) kind = "S";
        else return;
        int value = Integer.parseInt(line.substring(line.indexOf('=') + 1).trim());
        Class<?> vmClass = loader.loadClass("com.hsae.core.vehicle.VehicleManager");
        Field vmField = vmClass.getDeclaredField("vm");
        vmField.setAccessible(true);
        Object vm = vmField.get(null);
        if (vm == null) throw new IllegalStateException("VehicleManager.vm is null");
        if ("G".equals(kind)) {
            vmClass.getMethod("onVehicleGearInfoResponse", int.class).invoke(vm, Integer.valueOf(value));
        } else if ("T".equals(kind)) {
            vmClass.getMethod("onTurnSignalsInfoResponse", int.class).invoke(vm, Integer.valueOf(value));
        } else {
            vmClass.getMethod("onVehicleSpeedInfoResponse", int.class).invoke(vm, Integer.valueOf(value));
        }
        Log.i(TAG, "testcmd " + line);
    }
}
