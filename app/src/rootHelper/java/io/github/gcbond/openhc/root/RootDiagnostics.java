package io.github.gcbond.openhc.root;

import android.os.Process;
import java.io.*;
import java.util.Properties;

/** 固定只读命令集。root 进程拥有其子进程，因此可在超时后销毁，不依赖 app 杀 root 子进程。 */
public final class RootDiagnostics {
    private static final int MAX_BYTES = 64 * 1024;
    public static void main(String[] args) throws Exception {
        if (args.length != 2) return;
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); } catch (RuntimeException ignored) { }
        File base = new File("/data/data/io.github.gcbond.openhc/files/diagnostics").getCanonicalFile();
        File dir = new File(args[0]).getCanonicalFile();
        if (!dir.getPath().startsWith(base.getPath() + File.separator) || !dir.isDirectory()) return;
        Properties root = new Properties();
        root.setProperty("uid", Integer.toString(Process.myUid()));
        root.setProperty("root", Boolean.toString(Process.myUid() == 0));
        store(new File(dir, "root-status.properties"), root);
        if (Process.myUid() != 0) return;
        String[][] commands = {
            {"audio", "/system/bin/dumpsys", "audio"},
            {"audio-flinger", "/system/bin/dumpsys", "media.audio_flinger"},
            {"cpu", "/system/bin/dumpsys", "cpuinfo"},
            {"usb", "/system/bin/dumpsys", "usb"},
            {"kernel", "/system/bin/dmesg"},
            {"logcat", "/system/bin/logcat", "-d", "-v", "threadtime", "AudioTrack:V", "AudioFlinger:V", "OpenHC-Audio:V", "OpenHC-Session:V", "OpenHC-Video:V", "UsbHostManager:V", "UsbDeviceManager:V", "AndroidRuntime:E", "DEBUG:E", "*:S"}
        };
        for (String[] spec : commands) {
            String[] command = new String[spec.length - 1];
            System.arraycopy(spec, 1, command, 0, command.length);
            run(dir, spec[0], command);
        }
        int pid = Integer.parseInt(args[1]);
        if (pid > 0) {
            File proc = new File("/proc/" + pid);
            String name = new String(read(new File(proc, "cmdline"), 256), "UTF-8");
            if (name.startsWith("io.github.gcbond.openhc\0")) {
                write(new File(dir, "root-process.txt"), read(new File(proc, "status"), MAX_BYTES));
                ByteArrayOutputStream stats = new ByteArrayOutputStream();
                File[] tasks = new File(proc, "task").listFiles();
                if (tasks != null) for (File task : tasks) {
                    if (stats.size() >= MAX_BYTES) break;
                    byte[] item = read(new File(task, "stat"), 1024);
                    stats.write(item, 0, Math.min(item.length, MAX_BYTES - stats.size()));
                    stats.write('\n');
                }
                write(new File(dir, "root-threads.txt"), stats.toByteArray());
            }
        }
    }

    private static void run(File dir, String label, String[] command) throws Exception {
        Properties status = new Properties();
        long at = System.nanoTime();
        java.lang.Process process = null;
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final boolean[] truncated = {false};
        Thread reader = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            final InputStream input = process.getInputStream();
            reader = new Thread(new Runnable() { public void run() {
                byte[] data = new byte[2048];
                try {
                    int n;
                    while ((n = input.read(data)) >= 0) synchronized (bytes) {
                        int keep = Math.min(n, MAX_BYTES - bytes.size());
                        if (keep > 0) bytes.write(data, 0, keep);
                        if (keep < n) truncated[0] = true;
                    }
                } catch (IOException ignored) { }
            }}, "OpenHC-RootSnapshot");
            reader.setDaemon(true); reader.start();
            String result = "timeout";
            while ((System.nanoTime() - at) / 1000000L < 1000L) {
                try {
                    int exit = process.exitValue(); status.setProperty("exitCode", Integer.toString(exit));
                    result = exit == 0 ? "ok" : "exit_nonzero"; break;
                } catch (IllegalThreadStateException busy) { Thread.sleep(20); }
            }
            status.setProperty("status", result);
        } catch (Exception error) {
            status.setProperty("status", "failed"); status.setProperty("error", error.getClass().getSimpleName());
        } finally {
            if (process != null) process.destroy();
            if (reader != null) reader.join(100);
            synchronized (bytes) {
                status.setProperty("truncated", Boolean.toString(truncated[0] || (reader != null && reader.isAlive())));
                write(new File(dir, "root-" + label + ".txt"), bytes.toByteArray());
            }
            status.setProperty("elapsedMs", Long.toString((System.nanoTime() - at) / 1000000L));
            store(new File(dir, "root-" + label + ".properties"), status);
        }
    }
    private static byte[] read(File file, int limit) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(); byte[] data = new byte[1024]; int n;
            while (out.size() < limit && (n = in.read(data, 0, Math.min(data.length, limit - out.size()))) > 0) out.write(data, 0, n);
            return out.toByteArray();
        } finally { in.close(); }
    }
    private static void write(File file, byte[] data) throws IOException {
        FileOutputStream out = new FileOutputStream(file); try { out.write(data); } finally { out.close(); }
    }
    private static void store(File file, Properties p) throws IOException {
        FileOutputStream out = new FileOutputStream(file); try { p.store(out, "OpenHC bounded system snapshot"); } finally { out.close(); }
    }
}
