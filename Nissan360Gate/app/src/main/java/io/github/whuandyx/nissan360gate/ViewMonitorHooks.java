package io.github.whuandyx.nissan360gate;

import android.content.Intent;
import android.os.SystemClock;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Hooks in com.hsae.d531mc.vm (ViewMonitor, android.uid.system).
 * They only suppress the original Activity launch in the exact blocked
 * episode. No global reverse state is changed.
 */
final class ViewMonitorHooks {
    static final String PACKAGE = "com.hsae.d531mc.vm";
    private static final String SERVICE = "com.hsae.d531mc.vm.ReverseSignalService";
    private static final String WINDOW_ACTIVITY = "com.hsae.d531mc.vm.WindowActivity";
    private static final String RESTART_RECEIVER = "com.hsae.d531mc.vm.WindowBroadcastReceiver";
    private static final String ACTION_RESTART = "com.hsae.restart.activity";
    private static final String EXTRA_RESTART = "restart_subname";
    private static final String REVERSE_ACTIVITY_NAME = "ReverseActivity";

    private ViewMonitorHooks() {
    }

    static void install(final ClassLoader loader) {
        boolean ok = true;
        StringBuilder detail = new StringBuilder();

        try {
            XposedHelpers.findAndHookMethod(SERVICE, loader, "setRvmReverseState", boolean.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object v = param.args == null ? null : param.args[0];
                                if (v instanceof Boolean) GateRuntime.INSTANCE.onSignal((Boolean) v);
                            } catch (Throwable t) {
                                GateRuntime.INSTANCE.markFault("onSignal:" + t);
                            }
                        }
                    });
            detail.append("set=ok;");
        } catch (Throwable t) {
            ok = false;
            detail.append("set=FAIL:").append(t.getClass().getSimpleName()).append(';');
            XposedBridge.log(t);
        }

        try {
            XposedHelpers.findAndHookMethod(SERVICE, loader, "startRvmActivity", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        long now = SystemClock.elapsedRealtime();
                        if (GateRuntime.INSTANCE.shouldBlock(now)) {
                            param.setResult(null); // skip only this original startActivity call
                        }
                    } catch (Throwable t) {
                        GateRuntime.INSTANCE.markFault("startSwitch:" + t);
                    }
                }
            });
            detail.append("start=ok;");
        } catch (Throwable t) {
            ok = false;
            detail.append("start=FAIL:").append(t.getClass().getSimpleName()).append(';');
            XposedBridge.log(t);
        }

        try {
            XposedHelpers.findAndHookMethod(RESTART_RECEIVER, loader, "onReceive",
                    android.content.Context.class, Intent.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object raw = param.args == null || param.args.length < 2 ? null : param.args[1];
                                if (!(raw instanceof Intent)) return;
                                Intent intent = (Intent) raw;
                                if (!ACTION_RESTART.equals(intent.getAction())) return;
                                String sub = intent.getStringExtra(EXTRA_RESTART);
                                if (!REVERSE_ACTIVITY_NAME.equals(sub)) return;
                                long now = SystemClock.elapsedRealtime();
                                if (GateRuntime.INSTANCE.shouldBlock(now)) param.setResult(null);
                            } catch (Throwable t) {
                                GateRuntime.INSTANCE.markFault("restartSwitch:" + t);
                            }
                        }
                    });
            detail.append("restart=ok;");
        } catch (Throwable t) {
            ok = false;
            detail.append("restart=FAIL:").append(t.getClass().getSimpleName()).append(';');
            XposedBridge.log(t);
        }

        if (BuildConfig.DEBUG) {
            try {
                XposedHelpers.findAndHookMethod(SERVICE, loader, "onCreate", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        DebugInjector.setReverseService(param.thisObject);
                    }
                });
                detail.append("create=capture;");
            } catch (Throwable t) {
                detail.append("create=FAIL:").append(t.getClass().getSimpleName()).append(';');
                XposedBridge.log(t);
            }
        }

        try {
            XposedHelpers.findAndHookMethod(WINDOW_ACTIVITY, loader, "addWindowView", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        // Detection only. Reaching this while blocked proves the entry gate
                        // missed; fail open for this episode (do not hide a half-started Activity).
                        long now = SystemClock.elapsedRealtime();
                        if (GateRuntime.INSTANCE.shouldBlock(now)) GateRuntime.INSTANCE.onGateMiss(now);
                    } catch (Throwable t) {
                        GateRuntime.INSTANCE.markFault("windowDetect:" + t);
                    }
                }
            });
            detail.append("window=ok;");
        } catch (Throwable t) {
            ok = false;
            detail.append("window=FAIL:").append(t.getClass().getSimpleName()).append(';');
            XposedBridge.log(t);
        }

        GateRuntime.INSTANCE.setHookResult(ok, detail.toString());
        GateRuntime.INSTANCE.start(loader);
        if (BuildConfig.DEBUG) DebugInjector.start(loader, true);
        XposedBridge.log("Nissan360Gate ViewMonitor hooks: " + detail);
    }
}
