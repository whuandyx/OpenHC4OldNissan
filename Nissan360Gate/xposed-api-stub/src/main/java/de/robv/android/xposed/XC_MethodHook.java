package de.robv.android.xposed;

import java.lang.reflect.Member;

/** Compile-time stub of the classic Xposed API (XposedBridge v54). Not packaged. */
public abstract class XC_MethodHook {
    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
    }

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
    }

    public static class MethodHookParam {
        public Object[] args;
        public Member method;
        public Object thisObject;

        public Object getResult() {
            return null;
        }

        public void setResult(Object result) {
        }

        public Throwable getThrowable() {
            return null;
        }

        public boolean hasThrowable() {
            return false;
        }
    }

    public class Unhook {
    }
}
