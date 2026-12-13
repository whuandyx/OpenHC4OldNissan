package io.github.gcbond.openhc.diagnostics;

import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.RemoteException;

import dalvik.system.PathClassLoader;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.io.File;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Small, read-only probe for the HSAE vehicle and reverse binders.
 *
 * <p>The platform implementation deliberately talks to the AIDL interfaces from the
 * installed {@code autosdk.jar}; it does not use the SDK's manager singletons.  This keeps
 * polling to the fixed getter allow-list below and avoids their callback/recovery paths.</p>
 */
public final class VehicleReadOnlyProbe {
    private static final String UNKNOWN = "unknown";
    private static final String SDK_JAR = "/system/framework/autosdk.jar";

    public enum Status {
        OK("ok"),
        MISSING_SERVICE("missing_service"),
        PERMISSION_DENIED("permission_denied"),
        SDK_UNAVAILABLE("sdk_unavailable"),
        DEAD_BINDER("dead_binder"),
        ERROR("error");

        private final String wireValue;

        Status(String wireValue) {
            this.wireValue = wireValue;
        }

        public String wireValue() {
            return wireValue;
        }
    }

    /** A getter result with an explicit status; failures never carry a fabricated value. */
    public static final class ReadResult<T> {
        private final Status status;
        private final T value;

        private ReadResult(Status status, T value) {
            this.status = status;
            this.value = value;
        }

        public static <T> ReadResult<T> success(T value) {
            if (value == null) throw new IllegalArgumentException("successful read needs a value");
            return new ReadResult<T>(Status.OK, value);
        }

        public static <T> ReadResult<T> ok(T value) {
            return success(value);
        }

        public static <T> ReadResult<T> failure(Status status) {
            if (status == null || status == Status.OK) {
                throw new IllegalArgumentException("failure status required");
            }
            return new ReadResult<T>(status, null);
        }

        public Status status() {
            return status;
        }

        public T value() {
            return value;
        }

        public boolean isSuccess() {
            return status == Status.OK && value != null;
        }
    }

    /**
     * Fixed read-only OEM getter allow-list.  There is intentionally no generic invoke or
     * callback registration method here, so adding a write-capable SDK call requires an
     * explicit API change and review.
     */
    public interface Backend {
        ReadResult<Integer> getSpeed();

        ReadResult<Boolean> getReverseState();

        ReadResult<Integer> getFrameType();

        ReadResult<Boolean> getQuickReverseState();

        ReadResult<Integer> getCameraType();

        ReadResult<Integer> getTurnLight();
    }

    private final Backend backend;

    /** Build a probe backed by the installed Android/HSAE binder services. */
    public VehicleReadOnlyProbe() {
        this(new PlatformBackend());
    }

    /** Build a probe with a pure backend, useful for JVM tests and controlled callers. */
    public VehicleReadOnlyProbe(Backend backend) {
        if (backend == null) throw new NullPointerException("backend");
        this.backend = backend;
    }

    /**
     * Minimal polling sample: exactly speed, shared reverse state, AVM frame type and turn light.
     */
    public Map<String, String> sample() {
        return collect(false);
    }

    /**
     * Capability snapshot: the sample plus the less-frequent diagnostic getters.
     */
    public Map<String, String> snapshot() {
        return collect(true);
    }

    /** 环境信息不发Binder请求，供周期采集的首次记录使用。 */
    public static Map<String, String> environmentSnapshot() {
        LinkedHashMap<String, String> result = new LinkedHashMap<String, String>();
        addSnapshotMetadata(result);
        return Collections.unmodifiableMap(result);
    }

    private Map<String, String> collect(final boolean includeCapabilities) {
        final LinkedHashMap<String, String> out = new LinkedHashMap<String, String>();
        out.put("probe_read_only", "true");
        out.put("speed_unit", UNKNOWN);
        out.put("speed_validity", "unverified");
        out.put("mcu_sample_age_ms", UNKNOWN);
        out.put("gear_status", "not_exposed_by_oem_binder");

        ReadResult<Integer> speed = safely(new ReadOperation<Integer>() {
            @Override public ReadResult<Integer> read() { return backend.getSpeed(); }
        });
        ReadResult<Boolean> reverse = safely(new ReadOperation<Boolean>() {
            @Override public ReadResult<Boolean> read() { return backend.getReverseState(); }
        });
        ReadResult<Integer> frame = safely(new ReadOperation<Integer>() {
            @Override public ReadResult<Integer> read() { return backend.getFrameType(); }
        });

        addInteger(out, "speed_raw", "speed_status", speed);
        addBoolean(out, "reverse_active", "reverse_status", reverse);
        addInteger(out, "avm_frame", "avm_frame_status", frame);
        ReadResult<Integer> turnLight = safely(new ReadOperation<Integer>() {
            @Override public ReadResult<Integer> read() { return backend.getTurnLight(); }
        });
        addInteger(out, "turn_light_raw", "turn_light_status", turnLight);
        out.put("trigger_source", "unknown");
        out.put("physical_reverse", "unknown");

        if (includeCapabilities) {
            ReadResult<Boolean> quickReverse = safely(new ReadOperation<Boolean>() {
                @Override public ReadResult<Boolean> read() { return backend.getQuickReverseState(); }
            });
            ReadResult<Integer> cameraType = safely(new ReadOperation<Integer>() {
                @Override public ReadResult<Integer> read() { return backend.getCameraType(); }
            });
            addBoolean(out, "quick_reverse_active", "quick_reverse_status", quickReverse);
            addInteger(out, "camera_type", "camera_type_status", cameraType);
            addSnapshotMetadata(out);
        }

        boolean complete = isOkStatus(out, "speed_status")
                && isOkStatus(out, "reverse_status")
                && isOkStatus(out, "avm_frame_status")
                && isOkStatus(out, "turn_light_status");
        if (includeCapabilities) {
            complete = complete && isOkStatus(out, "quick_reverse_status")
                    && isOkStatus(out, "camera_type_status")
                    && isOkStatus(out, "turn_light_status");
        }
        out.put("probe_status", complete ? Status.OK.wireValue() : "partial");
        if (backend instanceof PlatformBackend) ((PlatformBackend) backend).appendSetupDiagnostics(out);
        return Collections.unmodifiableMap(new LinkedHashMap<String, String>(out));
    }

    private static boolean isOkStatus(Map<String, String> out, String statusKey) {
        return Status.OK.wireValue().equals(out.get(statusKey));
    }

    private static void addInteger(Map<String, String> out, String key, String statusKey,
                                   ReadResult<Integer> result) {
        String status = statusOf(result);
        if (result != null && result.isSuccess()) {
            if (result.value() instanceof Integer) {
                out.put(key, Integer.toString(result.value()));
                out.put(statusKey, Status.OK.wireValue());
                return;
            }
            status = Status.ERROR.wireValue();
        }
        out.put(key, UNKNOWN);
        out.put(statusKey, status);
    }

    private static void addBoolean(Map<String, String> out, String key, String statusKey,
                                   ReadResult<Boolean> result) {
        String status = statusOf(result);
        if (result != null && result.isSuccess()) {
            if (result.value() instanceof Boolean) {
                out.put(key, Boolean.toString(result.value()));
                out.put(statusKey, Status.OK.wireValue());
                return;
            }
            status = Status.ERROR.wireValue();
        }
        out.put(key, UNKNOWN);
        out.put(statusKey, status);
    }

    private static String statusOf(ReadResult<?> result) {
        return result == null || result.status() == null ? Status.ERROR.wireValue() : result.status().wireValue();
    }

    private static void addSnapshotMetadata(Map<String, String> out) {
        out.put("java.vm.name", boundedProperty("java.vm.name"));
        out.put("java.vm.version", boundedProperty("java.vm.version"));
        out.put("xposed_bridge_present", Boolean.toString(new File("/system/framework/XposedBridge.jar").exists()));
        out.put("sdk_path_present", Boolean.toString(new File(SDK_JAR).exists()));
    }

    private static String boundedProperty(String name) {
        String value;
        try {
            value = System.getProperty(name);
        } catch (SecurityException denied) {
            return UNKNOWN;
        }
        if (value == null || value.length() == 0) return UNKNOWN;
        StringBuilder safe = new StringBuilder(Math.min(value.length(), 64));
        int limit = Math.min(value.length(), 64);
        for (int i = 0; i < limit; i++) {
            char c = value.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-'
                    || c == '/' || c == ':' || c == '+') {
                safe.append(c);
            } else {
                safe.append('_');
            }
        }
        return safe.length() == 0 ? UNKNOWN : safe.toString();
    }

    private interface ReadOperation<T> {
        ReadResult<T> read();
    }

    private static <T> ReadResult<T> safely(ReadOperation<T> operation) {
        try {
            ReadResult<T> result = operation.read();
            return result == null ? ReadResult.<T>failure(Status.ERROR) : result;
        } catch (Throwable error) {
            if (error instanceof ThreadDeath) throw (ThreadDeath) error;
            if (error instanceof VirtualMachineError) throw (VirtualMachineError) error;
            return ReadResult.failure(Status.ERROR);
        }
    }

    /**
     * Android backend.  It resolves only the two documented AIDL interfaces and caches the
     * resulting classes/proxies until the corresponding binder dies.
     */
    public static final class PlatformBackend implements Backend {
        private static final String VEHICLE_SERVICE = "com.hsae.auto.IBINDER_VEHICLE";
        private static final String REVERSE_SERVICE = "com.hsae.auto.IBINDER_REVERSE";
        private static final String VEHICLE_DESCRIPTOR = "com.hsae.autosdk.vehicle.IVehicle";
        private static final String REVERSE_DESCRIPTOR = "com.hsae.autosdk.reverse.IReverse";

        private final Object lock = new Object();
        private Method serviceManagerGetService;
        private Status serviceManagerStatus;

        private ClassLoader sdkLoader;
        private Class<?> vehicleStubClass;
        private Class<?> vehicleInterfaceClass;
        private Method vehicleAsInterface;
        private Method vehicleGetSpeed;
        private Method vehicleGetTurnLight;
        private IBinder vehicleBinder;
        private Object vehicleProxy;

        private Class<?> reverseStubClass;
        private Class<?> reverseInterfaceClass;
        private Method reverseAsInterface;
        private Method reverseGetReverseState;
        private Method reverseGetFrameType;
        private Method reverseGetQuickReverseState;
        private Method reverseGetCameraType;
        private IBinder reverseBinder;
        private Object reverseProxy;

        private Status sdkStatus;
        private String sdkSetupPhase = "not_started";
        private String sdkSetupError = "none";

        private void appendSetupDiagnostics(Map<String, String> out) {
            synchronized (lock) {
                out.put("sdk_setup_phase", sdkSetupPhase);
                out.put("sdk_setup_error_type", sdkSetupError);
            }
        }

        @Override public ReadResult<Integer> getSpeed() {
            Endpoint endpoint = vehicleEndpoint();
            if (!endpoint.ready()) return ReadResult.failure(endpoint.status);
            return invokeInteger(endpoint.proxy, vehicleGetSpeed, endpoint.binder, false);
        }

        @Override public ReadResult<Integer> getTurnLight() {
            Endpoint endpoint = vehicleEndpoint();
            if (!endpoint.ready()) return ReadResult.failure(endpoint.status);
            return invokeInteger(endpoint.proxy, vehicleGetTurnLight, endpoint.binder, false);
        }

        @Override public ReadResult<Boolean> getReverseState() {
            Endpoint endpoint = reverseEndpoint();
            if (!endpoint.ready()) return ReadResult.failure(endpoint.status);
            return invokeBoolean(endpoint.proxy, reverseGetReverseState, endpoint.binder);
        }

        @Override public ReadResult<Integer> getFrameType() {
            Endpoint endpoint = reverseEndpoint();
            if (!endpoint.ready()) return ReadResult.failure(endpoint.status);
            try {
                Object raw = invoke(endpoint.proxy, reverseGetFrameType);
                if (!(raw instanceof Byte)) return ReadResult.failure(Status.ERROR);
                return ReadResult.success(((Byte) raw).intValue());
            } catch (Throwable error) {
                return failureForInvocation(error, endpoint.binder, true);
            }
        }

        @Override public ReadResult<Boolean> getQuickReverseState() {
            Endpoint endpoint = reverseEndpoint();
            if (!endpoint.ready()) return ReadResult.failure(endpoint.status);
            return invokeBoolean(endpoint.proxy, reverseGetQuickReverseState, endpoint.binder);
        }

        @Override public ReadResult<Integer> getCameraType() {
            Endpoint endpoint = reverseEndpoint();
            if (!endpoint.ready()) return ReadResult.failure(endpoint.status);
            return invokeInteger(endpoint.proxy, reverseGetCameraType, endpoint.binder, true);
        }

        private ReadResult<Integer> invokeInteger(Object proxy, Method method, IBinder binder,
                                                  boolean reverse) {
            try {
                Object raw = invoke(proxy, method);
                if (!(raw instanceof Integer)) return ReadResult.failure(Status.ERROR);
                return ReadResult.success((Integer) raw);
            } catch (Throwable error) {
                return failureForInvocation(error, binder, reverse);
            }
        }

        private ReadResult<Boolean> invokeBoolean(Object proxy, Method method, IBinder binder) {
            try {
                Object raw = invoke(proxy, method);
                if (!(raw instanceof Boolean)) return ReadResult.failure(Status.ERROR);
                return ReadResult.success((Boolean) raw);
            } catch (Throwable error) {
                return failureForInvocation(error, binder, true);
            }
        }

        private Object invoke(Object proxy, Method method) throws Throwable {
            try {
                return method.invoke(proxy);
            } catch (InvocationTargetException error) {
                Throwable cause = error.getCause();
                throw cause == null ? error : cause;
            }
        }

        private <T> ReadResult<T> failureForInvocation(Throwable error, IBinder binder, boolean reverse) {
            Status status = classify(error, false);
            boolean binderDead = false;
            try {
                binderDead = binder != null && !binder.isBinderAlive();
            } catch (RuntimeException ignored) {
                // Keep the original reflection/RPC error classification.
            }
            if (status == Status.DEAD_BINDER || binderDead) {
                invalidate(reverse);
                status = Status.DEAD_BINDER;
            }
            return ReadResult.failure(status);
        }

        private Endpoint vehicleEndpoint() {
            synchronized (lock) {
                if (!classesReady()) return Endpoint.failure(sdkStatus);
                return endpointLocked(false);
            }
        }

        private Endpoint reverseEndpoint() {
            synchronized (lock) {
                if (!classesReady()) return Endpoint.failure(sdkStatus);
                return endpointLocked(true);
            }
        }

        private boolean classesReady() {
            if (sdkStatus != null) return sdkStatus == Status.OK;
            try {
                sdkSetupPhase = "load_vehicle_interface";
                sdkLoader = new PathClassLoader(SDK_JAR, null, VehicleReadOnlyProbe.class.getClassLoader());
                vehicleInterfaceClass = Class.forName("com.hsae.autosdk.vehicle.IVehicle", true, sdkLoader);
                sdkSetupPhase = "load_vehicle_stub";
                vehicleStubClass = Class.forName("com.hsae.autosdk.vehicle.IVehicle$Stub", true, sdkLoader);
                sdkSetupPhase = "load_reverse_interface";
                reverseInterfaceClass = Class.forName("com.hsae.autosdk.reverse.IReverse", true, sdkLoader);
                sdkSetupPhase = "load_reverse_stub";
                reverseStubClass = Class.forName("com.hsae.autosdk.reverse.IReverse$Stub", true, sdkLoader);
                sdkSetupPhase = "map_read_only_getters";
                vehicleAsInterface = vehicleStubClass.getMethod("asInterface", IBinder.class);
                reverseAsInterface = reverseStubClass.getMethod("asInterface", IBinder.class);
                vehicleGetSpeed = vehicleInterfaceClass.getMethod("getSpeed");
                vehicleGetTurnLight = vehicleInterfaceClass.getMethod("getTurnLight");
                reverseGetReverseState = reverseInterfaceClass.getMethod("getReverseState");
                reverseGetFrameType = reverseInterfaceClass.getMethod("getFrameType");
                reverseGetQuickReverseState = reverseInterfaceClass.getMethod("getQuickReverseState");
                reverseGetCameraType = reverseInterfaceClass.getMethod("getCameraType");
                sdkStatus = Status.OK;
                sdkSetupPhase = "ready";
                return true;
            } catch (SecurityException denied) {
                sdkSetupError = denied.getClass().getSimpleName();
                sdkStatus = Status.PERMISSION_DENIED;
                return false;
            } catch (ClassNotFoundException missing) {
                sdkSetupError = missing.getClass().getSimpleName();
                sdkStatus = Status.SDK_UNAVAILABLE;
                return false;
            } catch (NoSuchMethodException missingMethod) {
                sdkSetupError = missingMethod.getClass().getSimpleName();
                sdkStatus = Status.SDK_UNAVAILABLE;
                return false;
            } catch (LinkageError unavailable) {
                sdkSetupError = unavailable.getClass().getSimpleName();
                sdkStatus = Status.SDK_UNAVAILABLE;
                return false;
            } catch (RuntimeException error) {
                sdkSetupError = error.getClass().getSimpleName();
                sdkStatus = Status.ERROR;
                return false;
            }
        }

        private Endpoint endpointLocked(boolean reverse) {
            IBinder cachedBinder = reverse ? reverseBinder : vehicleBinder;
            Object cachedProxy = reverse ? reverseProxy : vehicleProxy;
            if (cachedBinder != null && cachedProxy != null) {
                try {
                    if (!cachedBinder.isBinderAlive()) {
                        invalidate(reverse);
                        return Endpoint.failure(Status.DEAD_BINDER);
                    }
                    return Endpoint.success(cachedBinder, cachedProxy);
                } catch (SecurityException denied) {
                    return Endpoint.failure(Status.PERMISSION_DENIED);
                } catch (RuntimeException error) {
                    invalidate(reverse);
                    return Endpoint.failure(Status.DEAD_BINDER);
                }
            }

            ReadResult<IBinder> service = serviceBinder(reverse ? REVERSE_SERVICE : VEHICLE_SERVICE);
            if (!service.isSuccess()) return Endpoint.failure(service.status());
            IBinder binder = service.value();
            try {
                if (!binder.isBinderAlive()) {
                    return Endpoint.failure(Status.DEAD_BINDER);
                }
                String descriptor = binder.getInterfaceDescriptor();
                String expected = reverse ? REVERSE_DESCRIPTOR : VEHICLE_DESCRIPTOR;
                if (!expected.equals(descriptor)) return Endpoint.failure(Status.ERROR);
                Method asInterface = reverse ? reverseAsInterface : vehicleAsInterface;
                Object proxy = asInterface.invoke(null, binder);
                if (proxy == null) return Endpoint.failure(Status.ERROR);
                if (reverse) {
                    reverseBinder = binder;
                    reverseProxy = proxy;
                } else {
                    vehicleBinder = binder;
                    vehicleProxy = proxy;
                }
                return Endpoint.success(binder, proxy);
            } catch (SecurityException denied) {
                return Endpoint.failure(Status.PERMISSION_DENIED);
            } catch (Throwable error) {
                return Endpoint.failure(classify(error, true));
            }
        }

        private ReadResult<IBinder> serviceBinder(String name) {
            try {
                if (serviceManagerStatus == Status.PERMISSION_DENIED || serviceManagerStatus == Status.ERROR) {
                    return ReadResult.failure(serviceManagerStatus);
                }
                if (serviceManagerGetService == null) {
                    Class<?> manager = Class.forName("android.os.ServiceManager");
                    serviceManagerGetService = manager.getMethod("getService", String.class);
                }
                Object raw = serviceManagerGetService.invoke(null, name);
                if (raw == null) return ReadResult.failure(Status.MISSING_SERVICE);
                if (!(raw instanceof IBinder)) return ReadResult.failure(Status.ERROR);
                return ReadResult.success((IBinder) raw);
            } catch (SecurityException denied) {
                serviceManagerStatus = Status.PERMISSION_DENIED;
                return ReadResult.failure(Status.PERMISSION_DENIED);
            } catch (ClassNotFoundException missing) {
                serviceManagerStatus = Status.ERROR;
                return ReadResult.failure(Status.ERROR);
            } catch (NoSuchMethodException missingMethod) {
                serviceManagerStatus = Status.ERROR;
                return ReadResult.failure(Status.ERROR);
            } catch (InvocationTargetException invocation) {
                Status status = classify(invocation.getCause(), false);
                serviceManagerStatus = status == Status.PERMISSION_DENIED || status == Status.DEAD_BINDER
                        ? status : Status.ERROR;
                return ReadResult.failure(status);
            } catch (IllegalAccessException access) {
                serviceManagerStatus = Status.ERROR;
                return ReadResult.failure(Status.ERROR);
            } catch (LinkageError unavailable) {
                serviceManagerStatus = Status.ERROR;
                return ReadResult.failure(Status.ERROR);
            }
        }

        private void invalidate(boolean reverse) {
            synchronized (lock) {
                if (reverse) {
                    reverseBinder = null;
                    reverseProxy = null;
                } else {
                    vehicleBinder = null;
                    vehicleProxy = null;
                }
            }
        }

        private static Status classify(Throwable error, boolean setup) {
            Throwable cause = error;
            if (cause instanceof InvocationTargetException && ((InvocationTargetException) cause).getCause() != null) {
                cause = ((InvocationTargetException) cause).getCause();
            }
            if (cause instanceof SecurityException) return Status.PERMISSION_DENIED;
            if (cause instanceof DeadObjectException) return Status.DEAD_BINDER;
            if (cause instanceof RemoteException) return Status.ERROR;
            if (cause instanceof IllegalAccessException || (setup && cause instanceof NoSuchMethodException)) {
                return Status.SDK_UNAVAILABLE;
            }
            return Status.ERROR;
        }

        private static final class Endpoint {
            final IBinder binder;
            final Object proxy;
            final Status status;

            private Endpoint(IBinder binder, Object proxy, Status status) {
                this.binder = binder;
                this.proxy = proxy;
                this.status = status;
            }

            static Endpoint success(IBinder binder, Object proxy) {
                return new Endpoint(binder, proxy, Status.OK);
            }

            static Endpoint failure(Status status) {
                return new Endpoint(null, null, status == null ? Status.ERROR : status);
            }

            boolean ready() {
                return status == Status.OK && binder != null && proxy != null;
            }
        }
    }
}
