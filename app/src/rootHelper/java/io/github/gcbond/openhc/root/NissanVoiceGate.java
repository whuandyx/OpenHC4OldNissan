package io.github.gcbond.openhc.root;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** P350 shares key 32 with answer-call. Only the vendor's own VR decision authorizes a voice gesture. */
public final class NissanVoiceGate {
    private static final Pattern PREFIX = Pattern.compile(
        "^\\d{2}-\\d{2} (\\d{2}):(\\d{2}):(\\d{2})\\.(\\d{3})\\s+(\\d+)\\s+\\d+\\s+" +
        "(?:I\\s+NTDA 180411:\\s+HmiManager inputEventEx keyCode 32 action ([1-4])|D\\s+VoiceAdapter_log:\\s+startVR)\\s*$");
    private final int core;
    private int down = -1, released = -1;

    public NissanVoiceGate(int core) { this.core = core; }

    // Use the log timestamp, not reader scheduling time. Fail closed on clock changes.
    public boolean accept(String line, int adapter) {
        Matcher m = PREFIX.matcher(line);
        if (!m.matches()) return false;
        int time = ((Integer.parseInt(m.group(1)) * 60 + Integer.parseInt(m.group(2))) * 60
                + Integer.parseInt(m.group(3))) * 1000 + Integer.parseInt(m.group(4));
        String pid = m.group(5);
        if (m.group(6) == null) {
            if (adapter <= 0 || !pid.equals(String.valueOf(adapter))) return false;
            boolean matched = released >= 0 && time >= released && time - released <= 350;
            down = released = -1;
            return matched;
        }
        if (!pid.equals(String.valueOf(core))) return false;
        int action = Integer.parseInt(m.group(6));
        released = -1;
        if (action == 1 && down >= 0 && time >= down && time - down <= 1000) released = time;
        down = action == 4 ? time : -1;
        return false;
    }
}
