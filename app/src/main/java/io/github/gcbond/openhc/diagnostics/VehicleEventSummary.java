package io.github.gcbond.openhc.diagnostics;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.text.SimpleDateFormat;
import java.text.ParsePosition;
import java.util.Calendar;
import java.util.Locale;

/** 从厂商日志中仅提取固定车辆数值，不导出同tag下的VIN、授权key或任意原文。 */
public final class VehicleEventSummary {
    private static final Pattern SPEED = Pattern.compile("McuReceiver 65H_gotPeripheral\\.(AUTO_SPEED|VCAN_SPEED):.*total\\s*=\\s*(-?\\d{1,8})(?:\\D|$)");
    private static final Pattern SIGNAL = Pattern.compile("McuReceiver 65H_gotPeripheral\\.(REVERSE|GEAR|TURN_LIGHT):\\s*(?:data2\\s*=\\s*)?(-?\\d{1,8})(?:\\D|$)");
    private static final Pattern VOLUME = Pattern.compile("AudioVolumeConverter speedOffset speed\\s*:\\s*(-?\\d{1,8})\\s+mSpeedValue\\s*=\\s*(-?\\d{1,8})(?:\\D|$)");
    private static final Pattern LEVEL = Pattern.compile("AudioVolumeConverter calc(?:Income|Reduce)SpeedLevel mCurrentLevel\\s*=\\s*(-?\\d{1,8})\\s+speed\\s+(-?\\d{1,8})(?:\\D|$)");
    private static final Pattern GAIN = Pattern.compile("AudioVolumeConverter ChangeSpeedVolumeIncrease\\s+speedLevel\\s*=\\s*(-?\\d{1,8})(?:\\D|$)");
    private static final Pattern FRAME = Pattern.compile("ReverseManager onAVMChangeDAFrameResponse:\\s*frame\\s*=\\s*(-?\\d{1,8})(?:\\D|$)");
    private static final Pattern REVERSE = Pattern.compile("ReverseManager reverseState\\s*:\\s*(true|false)\\b");
    private static final Pattern TIME = Pattern.compile("^\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}");
    private VehicleEventSummary() { }

    /** logcat follows from its existing ring; exclude pre-arm events without clearing that ring. */
    public static String summarizeSince(String line, long startedWallMs) {
        String summary = summarize(line);
        if (summary == null) return null;
        Matcher time = TIME.matcher(line);
        if (!time.find()) return null;
        Calendar base = Calendar.getInstance();
        base.setTimeInMillis(startedWallMs);
        int year = base.get(Calendar.YEAR);
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
        format.setLenient(false);
        // Nearest year handles Dec31/Jan1 while preserving the device's local logcat clock.
        long nearest = Long.MIN_VALUE;
        long distance = Long.MAX_VALUE;
        for (int candidate = year - 1; candidate <= year + 1; candidate++) {
            java.util.Date parsed = format.parse(candidate + "-" + time.group(), new ParsePosition(0));
            if (parsed == null) continue;
            long delta = Math.abs(parsed.getTime() - startedWallMs);
            if (delta < distance) { distance = delta; nearest = parsed.getTime(); }
        }
        return nearest >= startedWallMs ? summary : null;
    }

    public static String summarize(String line) {
        if (line == null || line.length() > 8192) return null;
        String fields;
        Matcher m = SPEED.matcher(line);
        if (m.find()) fields = "event=" + m.group(1) + " speed_raw=" + m.group(2);
        else if ((m = SIGNAL.matcher(line)).find()) fields = "event=" + m.group(1) + " raw=" + m.group(2);
        else if ((m = VOLUME.matcher(line)).find()) fields = "event=volume_speed speed_raw=" + m.group(1) + " previous_raw=" + m.group(2);
        else if ((m = LEVEL.matcher(line)).find()) fields = "event=speed_volume_setting setting=" + m.group(1) + " speed_raw=" + m.group(2);
        else if ((m = GAIN.matcher(line)).find()) fields = "event=speed_volume_gain level=" + m.group(1);
        else if ((m = FRAME.matcher(line)).find()) fields = "event=avm_frame raw=" + m.group(1);
        else if ((m = REVERSE.matcher(line)).find()) fields = "event=camera_trigger active=" + m.group(1);
        else return null;
        Matcher time = TIME.matcher(line);
        return "wall=" + (time.find() ? time.group().replace(' ', '_') : "unknown") + " " + fields;
    }
}
