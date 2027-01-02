package io.github.whuandyx.nissan360gate.core;

/** Pure-Java settings shared by the app and the in-process hooks. */
public final class GateConfig {
    public static final int VERSION = 1;
    public static final int DEFAULT_THRESHOLD = 20;
    public static final int MIN_THRESHOLD = 20;
    public static final int MAX_THRESHOLD = 250;
    public static final int THRESHOLD_STEP = 5;
    public static final String MODE_OFF = "OFF";
    public static final String MODE_SHADOW = "SHADOW";
    public static final String MODE_ARMED = "ARMED";

    public final String mode;
    public final int thresholdKmh;
    public final boolean speedCalibrated;

    public GateConfig(String mode, int thresholdKmh, boolean speedCalibrated) {
        this.mode = normalizeMode(mode);
        this.thresholdKmh = clampThreshold(thresholdKmh);
        this.speedCalibrated = speedCalibrated;
    }

    public static GateConfig defaults() {
        return new GateConfig(MODE_OFF, DEFAULT_THRESHOLD, false);
    }

    public static String normalizeMode(String mode) {
        if (mode == null) return MODE_OFF;
        String m = mode.trim();
        if (MODE_SHADOW.equalsIgnoreCase(m)) return MODE_SHADOW;
        if (MODE_ARMED.equalsIgnoreCase(m)) return MODE_ARMED;
        return MODE_OFF;
    }

    public static int clampThreshold(int threshold) {
        if (threshold < MIN_THRESHOLD) return MIN_THRESHOLD;
        if (threshold > MAX_THRESHOLD) return MAX_THRESHOLD;
        int rounded = ((threshold + THRESHOLD_STEP / 2) / THRESHOLD_STEP) * THRESHOLD_STEP;
        if (rounded < MIN_THRESHOLD) return MIN_THRESHOLD;
        if (rounded > MAX_THRESHOLD) return MAX_THRESHOLD;
        return rounded;
    }

    public boolean isArmed() {
        return MODE_ARMED.equals(mode);
    }

    public GateConfig withMode(String newMode) {
        return new GateConfig(newMode, thresholdKmh, speedCalibrated);
    }

    public GateConfig withThreshold(int newThreshold) {
        return new GateConfig(mode, newThreshold, speedCalibrated);
    }

    public GateConfig withCalibrated(boolean calibrated) {
        return new GateConfig(mode, thresholdKmh, calibrated);
    }

    /** Returns defaults (OFF) for malformed input; one bad line must never arm the gate. */
    public static GateConfig parse(String text) {
        if (text == null) return defaults();
        GateConfig result = defaults();
        String mode = MODE_OFF;
        int threshold = DEFAULT_THRESHOLD;
        boolean calibrated = false;
        int version = VERSION;
        String[] lines = text.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.length() == 0 || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            if ("version".equals(key)) {
                try { version = Integer.parseInt(value); } catch (NumberFormatException e) { version = -1; }
            } else if ("mode".equals(key)) {
                mode = normalizeMode(value);
            } else if ("threshold".equals(key)) {
                try { threshold = Integer.parseInt(value); } catch (NumberFormatException e) { threshold = DEFAULT_THRESHOLD; }
            } else if ("speed_calibrated".equals(key)) {
                calibrated = "1".equals(value) || "true".equalsIgnoreCase(value);
            }
        }
        if (version != VERSION) return defaults();
        return new GateConfig(mode, threshold, calibrated);
    }

    public String format() {
        return "version=" + VERSION + "\n" +
                "mode=" + mode + "\n" +
                "threshold=" + thresholdKmh + "\n" +
                "speed_calibrated=" + (speedCalibrated ? "1" : "0") + "\n";
    }
}
