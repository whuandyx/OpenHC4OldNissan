package de.robv.android.xposed;

/** Compile-time stub of the classic Xposed API (XposedBridge v54). Not packaged. */
public final class XposedHelpers {
    public static Class<?> findClass(String className, ClassLoader classLoader) {
        throw new RuntimeException("stub");
    }

    public static XC_MethodHook.Unhook findAndHookMethod(Class<?> clazz, String methodName,
                                                          Object... parameterTypesAndCallback) {
        throw new RuntimeException("stub");
    }

    public static XC_MethodHook.Unhook findAndHookMethod(String className, ClassLoader classLoader,
                                                          String methodName, Object... parameterTypesAndCallback) {
        throw new RuntimeException("stub");
    }
}
