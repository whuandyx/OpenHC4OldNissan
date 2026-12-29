package io.github.whuandyx.nissan360gate;

/** World-readable exchange directory, created with root once during setup. */
public final class GatePaths {
    public static final String DIR = "/data/local/tmp/nissan360gate";
    public static final String CONFIG = DIR + "/config";
    public static final String STATUS = DIR + "/status";
    public static final String LOG = DIR + "/log";
    public static final String SOCKET_NAME = "nissan360gate.telemetry.v1";
    public static final String XPOSED_MODULE_PACKAGE = "io.github.whuandyx.nissan360gate";

    private GatePaths() {
    }
}
