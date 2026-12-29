package io.github.whuandyx.nissan360gate;

/** Text protocol from the AutoCore hook to the ViewMonitor gate runtime. */
public final class TelemetryCodec {
    public static final String PREFIX = "N360G";
    public static final int VERSION = 1;

    public static final class Decoded {
        public final long seq;
        public final String kind;
        public final int value;
        public final long sourceAt;

        Decoded(long seq, String kind, int value, long sourceAt) {
            this.seq = seq;
            this.kind = kind;
            this.value = value;
            this.sourceAt = sourceAt;
        }
    }

    private TelemetryCodec() {
    }

    public static String encode(long seq, String kind, int value, long sourceAt) {
        return PREFIX + "|" + VERSION + "|" + seq + "|" + kind + "|" + value + "|" + sourceAt;
    }

    public static Decoded decode(String line) {
        if (line == null) return null;
        String s = line.trim();
        if (s.length() == 0) return null;
        String[] p = s.split("\\|");
        if (p.length != 6 || !PREFIX.equals(p[0])) return null;
        try {
            if (Integer.parseInt(p[1]) != VERSION) return null;
            long seq = Long.parseLong(p[2]);
            String kind = p[3];
            if (!"S".equals(kind) && !"G".equals(kind) && !"T".equals(kind) && !"H".equals(kind)) return null;
            int value = Integer.parseInt(p[4]);
            long at = Long.parseLong(p[5]);
            return new Decoded(seq, kind, value, at);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
