package io.github.gcbond.openhc.root;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Process;
import android.util.Log;
import java.io.*;
import java.util.regex.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 只读 NTDA3 原厂日志中的切歌键和经语音适配器确认的短按；连接断开时关闭本次 logcat 子进程。 */
public final class RootNissanKeys {
    private static final String GATE_TAG = "OpenHC-KeyGate";
    private static final Pattern EVENT = Pattern.compile("^\\S+\\s+\\S+\\s+(\\d+)\\s+\\d+\\s+I\\s+NTDA 180411:\\s+HmiManager inputEventEx keyCode (26|27) action ([1-4])\\s*$");

    private static int[] parseEvent(String line, int core) {
        Matcher match = EVENT.matcher(line);
        if (!match.matches() || Integer.parseInt(match.group(1)) != core) return null;
        return new int[] {Integer.parseInt(match.group(2)), Integer.parseInt(match.group(3))};
    }
    private static int processPid(String process, String expectedUid) throws IOException {
        File[] processes = new File("/proc").listFiles();
        if (processes != null) for (File dir : processes) {
            if (!dir.getName().matches("[0-9]+")) continue;
            try {
                byte[] name = new byte[128];
                int length;
                try (FileInputStream in = new FileInputStream(new File(dir, "cmdline"))) { length = in.read(name); }
                if (length < 1 || !new String(name, 0, length, "UTF-8").split("\u0000", 2)[0].equals(process)) continue;
                try (BufferedReader in = new BufferedReader(new FileReader(new File(dir, "status")))) {
                    String line;
                    while ((line = in.readLine()) != null) if (line.startsWith("Uid:") && line.trim().split("\\s+")[1].equals(expectedUid))
                        return Integer.parseInt(dir.getName());
                }
            } catch (Exception ignored) { }
        }
        return -1;
    }

    public static void main(String[] args) {
        LocalSocket socket = new LocalSocket();
        java.lang.Process child = null;
        Thread reader = null;
        final AtomicBoolean stopping = new AtomicBoolean();
        final Object outputLock = new Object();
        try {
            if (Process.myUid() != 0 || Build.VERSION.SDK_INT < 16 || Build.VERSION.SDK_INT > 20 ||
                    !"HSAE".equalsIgnoreCase(Build.MANUFACTURER) || !Build.DISPLAY.startsWith("NTDA3"))
                throw new IOException("unsupported system");
            if ((args.length != 2 && args.length != 3) || !args[0].matches("openhc-keys-[a-f0-9]{32}")) throw new IOException("invalid arguments");
            final String marker = args[0];
            final int uid = Integer.parseInt(args[1]);
            if (uid < 10000) throw new IOException("invalid app uid");
            final int core = processPid("com.hsae.core", "1000");
            if (core < 1) throw new IOException("HSAE system core not found");
            final String voiceUid = args.length == 3 ? args[2] : "-1";
            socket.connect(new LocalSocketAddress(marker, LocalSocketAddress.Namespace.ABSTRACT));
            if (socket.getPeerCredentials().getUid() != uid) throw new IOException("unexpected socket peer");
            socket.setSoTimeout(250);
            final PrintWriter output = new PrintWriter(socket.getOutputStream(), true);
            // Android 4 会按空格拆分过滤规则，不能直接过滤含空格的 "NTDA 180411" 标签。
            // 仅为原厂语音标签增加 DEBUG。电话键原始事件不出辅助进程。
            child = new ProcessBuilder("/system/bin/logcat", "-b", "main", "-v", "threadtime", "*:I", "VoiceAdapter_log:D")
                    .redirectErrorStream(true).start();
            final java.lang.Process ownedChild = child;
            reader = new Thread(new Runnable() {
                public void run() {
                    boolean live = false;
                    boolean coreSeen = false;
                    NissanVoiceGate voice = new NissanVoiceGate(core);
                    Pattern coreLine = Pattern.compile("^\\S+\\s+\\S+\\s+" + core + "\\s+\\d+\\s+I\\s+NTDA 180411:.*$");
                    try (BufferedReader input = new BufferedReader(new InputStreamReader(ownedChild.getInputStream(), "UTF-8"))) {
                        String line;
                        while (!stopping.get() && (line = input.readLine()) != null) {
                            synchronized (outputLock) {
                            if (stopping.get()) break;
                            if (!live) {
                                if (line.contains(" " + GATE_TAG + ": " + marker)) {
                                    live = true;
                                    output.println("READY " + core);
                                }
                                continue;
                            }
                            if (!coreSeen && coreLine.matcher(line).matches()) {
                                coreSeen = true;
                                output.println("CORE_READY");
                            }
                            if (line.contains("inputEventEx keyCode 32 ") || line.contains("VoiceAdapter_log: startVR")) {
                                int adapter = -1;
                                if (line.contains("VoiceAdapter_log: startVR") && !voiceUid.equals("-1")) {
                                    try { adapter = processPid("com.hsae.voice.adapter", voiceUid); }
                                    catch (IOException ignored) { /* Voice unavailable, keep track controls. */ }
                                }
                                if (voice.accept(line, adapter)) output.println("VOICE");
                                continue;
                            }
                            int[] key = parseEvent(line, core);
                            if (key != null) output.println("KEY " + key[0] + " " + key[1]);
                            if (output.checkError()) break;
                            }
                        }
                    } catch (IOException ignored) { }
                    finally { stopping.set(true); }
                }
            }, "NissanKeyLog");
            reader.setDaemon(true);
            reader.start();
            Log.i(GATE_TAG, marker); // 跳过历史缓冲，只处理本次监听开始后的按键。
            System.out.println("NISSAN_KEYS START uid=" + uid + " corePid=" + core + " logcatStarted=true");
            // 应用关闭 socket 会得到 EOF；本辅助进程不保留后台守护服务。
            InputStream commands = socket.getInputStream();
            while (!stopping.get()) {
                try { if (commands.read() < 0) break; }
                catch (IOException waiting) {
                    // KitKat LocalSocket 对 EAGAIN 不包装 SocketTimeoutException。
                    String message = waiting.getMessage();
                    if (!(waiting instanceof InterruptedIOException) && !"Try again".equals(message) &&
                            (message == null || !message.contains("Resource temporarily unavailable"))) throw waiting;
                }
            }
        } catch (Exception | LinkageError e) {
            System.err.println("NISSAN_KEYS FAILED " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            stopping.set(true);
            // API19 的 native socket I/O 不容忍并发 close：读线程到此已退出，写线程由锁隔离。
            synchronized (outputLock) { try { socket.close(); } catch (IOException ignored) { } }
            if (child != null) child.destroy();
            if (reader != null) try { reader.join(1000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        System.out.println("NISSAN_KEYS STOP");
        System.exit(0);
    }
}
