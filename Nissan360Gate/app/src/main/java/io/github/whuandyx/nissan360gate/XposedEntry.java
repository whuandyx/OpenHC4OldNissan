package io.github.whuandyx.nissan360gate;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** Classic Xposed entry point (assets/xposed_init). */
public final class XposedEntry implements IXposedHookLoadPackage {
    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || lpparam.packageName == null) return;
        try {
            if (ViewMonitorHooks.PACKAGE.equals(lpparam.packageName)) {
                XposedBridge.log("Nissan360Gate loading ViewMonitor hooks in " + lpparam.processName);
                ViewMonitorHooks.install(lpparam.classLoader);
            } else if (AutoCoreHooks.PACKAGE.equals(lpparam.packageName)) {
                XposedBridge.log("Nissan360Gate loading AutoCore telemetry in " + lpparam.processName);
                AutoCoreHooks.install(lpparam.classLoader);
            }
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }
}
