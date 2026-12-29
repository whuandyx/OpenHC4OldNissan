package io.github.whuandyx.nissan360gate;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Read-only instrumentation of the vehicle service which owns the MCU
 * callbacks. We timestamp the values at the callback itself, not at a later
 * Binder poll.
 */
final class AutoCoreHooks {
    static final String PACKAGE = "com.hsae.core";
    private static final String VEHICLE_MANAGER = "com.hsae.core.vehicle.VehicleManager";

    private AutoCoreHooks() {
    }

    static void install(ClassLoader loader) {
        boolean ok = true;
        StringBuilder detail = new StringBuilder();

        try {
            XposedHelpers.findAndHookMethod(VEHICLE_MANAGER, loader, "onVehicleSpeedInfoResponse", int.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                TelemetryClient.emit("S", asInt(param));
                            } catch (Throwable ignored) { }
                        }
                    });
            detail.append("speed=ok;");
        } catch (Throwable t) {
            ok = false;
            detail.append("speed=FAIL:").append(t.getClass().getSimpleName()).append(';');
            XposedBridge.log(t);
        }

        try {
            XposedHelpers.findAndHookMethod(VEHICLE_MANAGER, loader, "onVehicleGearInfoResponse", int.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                TelemetryClient.emit("G", asInt(param));
                            } catch (Throwable ignored) { }
                        }
                    });
            detail.append("gear=ok;");
        } catch (Throwable t) {
            ok = false;
            detail.append("gear=FAIL:").append(t.getClass().getSimpleName()).append(';');
            XposedBridge.log(t);
        }

        try {
            XposedHelpers.findAndHookMethod(VEHICLE_MANAGER, loader, "onTurnSignalsInfoResponse", int.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                TelemetryClient.emit("T", asInt(param));
                            } catch (Throwable ignored) { }
                        }
                    });
            detail.append("turn=ok;");
        } catch (Throwable t) {
            ok = false;
            detail.append("turn=FAIL:").append(t.getClass().getSimpleName()).append(';');
            XposedBridge.log(t);
        }

        TelemetryClient.start(loader);
        if (BuildConfig.DEBUG) DebugInjector.start(loader, false);
        XposedBridge.log("Nissan360Gate AutoCore hooks ok=" + ok + " " + detail);
    }

    private static int asInt(XC_MethodHook.MethodHookParam param) {
        Object v = param.args == null || param.args.length < 1 ? null : param.args[0];
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }
}
