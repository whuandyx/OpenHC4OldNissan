package io.github.gcbond.openhc.root;

import android.os.Process;

import io.github.gcbond.openhc.diagnostics.VehicleReadOnlyProbe;

import java.util.Map;

/** One bounded, read-only vehicle snapshot for the existing root diagnostic command. */
public final class RootVehicleProbe {
    private static final int MAX_OUTPUT_CHARS = 4096;

    private RootVehicleProbe() {
    }

    public static void main(String[] args) {
        if (args != null && args.length != 0) return;
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
        } catch (RuntimeException ignored) {
            // Reporting remains useful even if this process cannot change its priority.
        }

        int uid;
        try {
            uid = Process.myUid();
        } catch (RuntimeException error) {
            uid = -1;
        }
        StringBuilder output = new StringBuilder(MAX_OUTPUT_CHARS);
        append(output, "uid", Integer.toString(uid));
        append(output, "root", Boolean.toString(uid == 0));
        append(output, "root_verified", Boolean.toString(uid == 0));
        append(output, "sample_started_elapsed_ms", Long.toString(android.os.SystemClock.elapsedRealtime()));
        System.out.print(output.toString());
        System.out.flush();
        int prefixLength = output.length();
        try {
            Map<String, String> snapshot = new VehicleReadOnlyProbe().snapshot();
            for (Map.Entry<String, String> entry : snapshot.entrySet()) {
                append(output, entry.getKey(), entry.getValue());
            }
        } catch (Throwable error) {
            if (error instanceof ThreadDeath) throw (ThreadDeath) error;
            if (error instanceof VirtualMachineError) throw (VirtualMachineError) error;
            append(output, "probe_status", VehicleReadOnlyProbe.Status.ERROR.wireValue());
        }
        append(output, "sample_completed_elapsed_ms", Long.toString(android.os.SystemClock.elapsedRealtime()));
        System.out.print(output.substring(prefixLength));
    }

    private static void append(StringBuilder output, String key, String value) {
        if (output.length() >= MAX_OUTPUT_CHARS) return;
        if (key == null || value == null) return;
        String line = key + "=" + value + "\n";
        int remaining = MAX_OUTPUT_CHARS - output.length();
        if (line.length() <= remaining) {
            output.append(line);
        } else if (remaining > 0) {
            output.append(line, 0, remaining);
        }
    }
}
