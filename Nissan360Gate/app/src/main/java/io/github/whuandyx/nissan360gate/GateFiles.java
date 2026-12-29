package io.github.whuandyx.nissan360gate;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;

/** Small text-file helpers. No Android dependencies except the caller's paths. */
public final class GateFiles {
    private static final Object WRITE_LOCK = new Object();

    private GateFiles() {
    }

    public static String readText(String path) {
        InputStream in = null;
        try {
            File f = new File(path);
            if (!f.exists() || f.length() <= 0 || f.length() > 1024 * 1024) return null;
            in = new FileInputStream(f);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignored) { }
        }
    }

    /** Writes a complete replacement via a temp file; makes the result world-readable. */
    public static boolean writeText(String path, String text) {
        synchronized (WRITE_LOCK) {
            File f = new File(path);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) return false;
            File tmp = new File(path + ".tmp");
            FileOutputStream out = null;
            try {
                out = new FileOutputStream(tmp);
                out.write(text.getBytes("UTF-8"));
                out.flush();
                try { out.getFD().sync(); } catch (Throwable ignored) { }
                out.close();
                out = null;
                if (!tmp.renameTo(f)) {
                    // Some Android 4.4 filesystems refuse an overwrite rename; fall back.
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    if (!tmp.renameTo(f)) return false;
                }
                // The module runs as android.uid.system and the app as another UID.
                //noinspection ResultOfMethodCallIgnored
                f.setReadable(true, false);
                return true;
            } catch (Throwable t) {
                return false;
            } finally {
                if (out != null) try { out.close(); } catch (IOException ignored) { }
                if (tmp.exists()) try { tmp.delete(); } catch (Throwable ignored) { }
            }
        }
    }

    public static boolean appendText(String path, String text) {
        synchronized (WRITE_LOCK) {
            File f = new File(path);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) return false;
            FileOutputStream out = null;
            try {
                if (f.exists() && f.length() > 64 * 1024) {
                    // Keep the log bounded and simple: drop it before appending again.
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
                out = new FileOutputStream(f, true);
                out.write(text.getBytes("UTF-8"));
                out.close();
                out = null;
                //noinspection ResultOfMethodCallIgnored
                f.setReadable(true, false);
                return true;
            } catch (Throwable t) {
                return false;
            } finally {
                if (out != null) try { out.close(); } catch (IOException ignored) { }
            }
        }
    }
}
