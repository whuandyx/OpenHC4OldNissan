package io.github.gcbond.openhc.root;

import android.os.Process;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import io.github.gcbond.openhc.diagnostics.VehicleEventSummary;

/** Manually armed, fixed two-minute read-only capture. No MCU queries or callbacks. */
public final class RootVehicleEvents {
    public static void main(String[] args) throws Exception {
        if (args.length != 0) return;
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
        System.out.println("capture_uid=" + Process.myUid());
        System.out.flush();
        if (Process.myUid() != 0) return;
        final long startedWallMs = System.currentTimeMillis();
        final java.lang.Process child = new ProcessBuilder("/system/bin/logcat", "-v", "threadtime",
                "NTDA 180411:V", "*:S").redirectErrorStream(true).start();
        final long deadline = SystemClock.elapsedRealtime() + 120000L;
        Thread watchdog = new Thread(new Runnable() { public void run() {
            try {
                while (SystemClock.elapsedRealtime() < deadline) Thread.sleep(250);
            } catch (InterruptedException ignored) { }
            child.destroy();
        }}, "OpenHC-VehicleDeadline");
        watchdog.setDaemon(true);
        watchdog.start();
        int bytes = 0, matched = 0;
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(child.getInputStream(), "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null && SystemClock.elapsedRealtime() < deadline) {
                String summary = VehicleEventSummary.summarizeSince(line, startedWallMs);
                if (summary == null) continue;
                matched++;
                int size = summary.length() + 1; // whitelist summary is ASCII
                if (bytes + size > 20000) {
                    System.out.println("capture_truncated=true");
                    break;
                }
                System.out.println(summary);
                bytes += size;
            }
        } finally {
            child.destroy();
            watchdog.interrupt();
            System.out.println("capture_matched_events=" + matched);
            System.out.flush();
        }
    }
}
