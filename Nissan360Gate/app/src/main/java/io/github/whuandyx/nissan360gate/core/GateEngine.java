package io.github.whuandyx.nissan360gate.core;

/**
 * Pure-Java decision state machine. All time values are in the Android
 * elapsedRealtime domain (the same monotonic clock in every process).
 *
 * The engine never mutates anything in the vehicle services: it only answers
 * whether a new cameraActive episode should suppress the original Activity
 * start.
 */
public final class GateEngine {
    public static final int SIGNAL_UNKNOWN = -1;
    public static final int SIGNAL_INACTIVE = 0;
    public static final int SIGNAL_ACTIVE = 1;
    public static final int GEAR_R = 2;
    public static final int SPEED_MAX = 250;
    public static final long SPEED_FRESH_MS = 500L;
    public static final long LINK_TIMEOUT_MS = 1500L;

    public static final class Verdict {
        public final boolean block;
        public final String reason;

        public Verdict(boolean block, String reason) {
            this.block = block;
            this.reason = reason;
        }
    }

    private GateConfig config = GateConfig.defaults();
    private int signal = SIGNAL_UNKNOWN;
    private boolean blocked;
    private String reason = "init";

    private int speedRaw;
    private long speedAt = -1L;
    private int gear = -1;
    private long gearAt = -1L;
    private int turn = -1;
    private long turnAt = -1L;
    private long linkLast = -1L;
    private long lastSeq = -1L;

    private long episode;
    private long episodeStart = -1L;
    private long lastDecisionAt = -1L;
    private long lastReleaseAt = -1L;
    private long signalChangedAt = -1L;
    private long decisionCount;
    private long blockCount;
    private long gateMisses;

    public synchronized void setConfig(GateConfig newConfig) {
        this.config = newConfig == null ? GateConfig.defaults() : newConfig;
    }

    public synchronized GateConfig getConfig() {
        return config;
    }

    /**
     * Called once at process attach with the current cameraActive snapshot.
     * If it is already active, the episode is treated as pre-existing: ALLOW
     * and do not create a decision for its remaining lifetime.
     */
    public synchronized void initializeSignal(boolean active, long now) {
        if (signal != SIGNAL_UNKNOWN) return;
        signal = active ? SIGNAL_ACTIVE : SIGNAL_INACTIVE;
        signalChangedAt = now;
        blocked = false;
        reason = active ? "attach_active" : "idle";
    }

    /** Hook after ReverseSignalService.setRvmReverseState(boolean). */
    public synchronized void onSignal(boolean on, long now) {
        if (on) {
            if (signal == SIGNAL_ACTIVE) return; // repeated setter inside one episode
            if (signal == SIGNAL_UNKNOWN) {
                // First observation without a usable initial snapshot: fail open.
                signal = SIGNAL_ACTIVE;
                blocked = false;
                reason = "attach_unknown";
                signalChangedAt = now;
                return;
            }
            // INACTIVE -> ACTIVE: the only point where a verdict is computed.
            episode++;
            episodeStart = now;
            signal = SIGNAL_ACTIVE;
            signalChangedAt = now;
            Verdict v = decide(now);
            blocked = v.block;
            reason = v.reason;
            decisionCount++;
            lastDecisionAt = now;
            if (blocked) blockCount++;
        } else {
            signal = SIGNAL_INACTIVE;
            signalChangedAt = now;
            if (blocked) lastReleaseAt = now;
            blocked = false;
            reason = "idle";
        }
    }

    /** Hook before ReverseSignalService.startRvmActivity / restart broadcast. */
    public synchronized boolean shouldBlock(long now) {
        if (blocked) releaseIfInvalid(now);
        return blocked;
    }

    /** Hook before WindowActivity.addWindowView: means the entry gate missed. */
    public synchronized void onGateMiss(long now) {
        if (!blocked) return;
        gateMisses++;
        blocked = false;
        reason = "gate_miss";
        lastReleaseAt = now;
    }

    /** Returns the single verdict for the current episode (for diagnostics/tests). */
    public synchronized Verdict verdictAt(long now) {
        if (!blocked) return new Verdict(false, reason);
        releaseIfInvalid(now);
        return new Verdict(blocked, reason);
    }

    /**
     * A telemetry line from AutoCore. sourceAt is the monotonic timestamp of
     * the vehicle-service callback (not the socket read time).
     */
    public synchronized void onTelemetry(long seq, String kind, int value, long sourceAt, long receivedAt) {
        if (kind == null) return;
        if (seq >= 0) lastSeq = seq;
        if (receivedAt >= 0) linkLast = receivedAt;
        if ("S".equals(kind)) {
            speedRaw = value;
            speedAt = sourceAt;
        } else if ("G".equals(kind)) {
            gear = value;
            gearAt = sourceAt;
        } else if ("T".equals(kind)) {
            turn = value;
            turnAt = sourceAt;
        } else if ("H".equals(kind)) {
            // heartbeat only
        } else {
            return;
        }
        if (blocked) releaseIfInvalid(receivedAt);
    }

    private Verdict decide(long now) {
        GateConfig c = config;
        if (!c.isArmed()) return allow("mode_" + c.mode);
        if (!linkAlive(now)) return allow("link_dead");
        if (!gearKnown()) return allow("gear_unknown");
        if (gear == GEAR_R) return allow("gear_r");
        if (gear < 1 || gear > 7) return allow("gear_invalid");
        if (!turnKnown()) return allow("turn_unknown");
        if (turn == 0) return allow("turn_inactive");
        if (!c.speedCalibrated) return allow("speed_uncalibrated");
        if (!speedKnown()) return allow("speed_unknown");
        if (speedRaw < 0 || speedRaw > SPEED_MAX) return allow("speed_invalid");
        long age = now - speedAt;
        if (age < 0 || age > SPEED_FRESH_MS) return allow("speed_stale");
        if (speedRaw <= c.thresholdKmh) return allow("speed_not_above_threshold");
        return new Verdict(true, "turn_above_threshold");
    }

    /**
     * While BLOCKed, speed crossing is deliberately NOT re-evaluated. Only loss
     * of a necessary source or a real R gear releases the episode.
     */
    private void releaseIfInvalid(long now) {
        if (!blocked) return;
        GateConfig c = config;
        String why = null;
        if (c == null || !c.isArmed()) {
            why = "mode_changed";
        } else if (!linkAlive(now)) {
            why = "link_lost";
        } else if (!gearKnown()) {
            why = "gear_unknown";
        } else if (gear == GEAR_R) {
            why = "gear_r";
        } else if (!c.speedCalibrated) {
            why = "speed_uncalibrated";
        } else if (!speedKnown()) {
            why = "speed_unknown";
        } else {
            long age = now - speedAt;
            if (age < 0 || age > SPEED_FRESH_MS) why = "speed_stale";
        }
        if (why != null) {
            blocked = false;
            reason = "release_" + why;
            lastReleaseAt = now;
        }
    }

    private static Verdict allow(String reason) {
        return new Verdict(false, reason);
    }

    private boolean linkAlive(long now) {
        return linkLast >= 0 && now >= linkLast && now - linkLast <= LINK_TIMEOUT_MS;
    }

    private boolean gearKnown() {
        return gearAt >= 0 && gear >= 1 && gear <= 7;
    }

    private boolean turnKnown() {
        return turnAt >= 0;
    }

    private boolean speedKnown() {
        return speedAt >= 0;
    }

    // ---- read-only state for status rendering and tests ----

    public synchronized int getSignal() { return signal; }
    public synchronized boolean isBlocked() { return blocked; }
    public synchronized String getReason() { return reason; }
    public synchronized int getSpeedRaw() { return speedRaw; }
    public synchronized long getSpeedAt() { return speedAt; }
    public synchronized int getGear() { return gear; }
    public synchronized long getGearAt() { return gearAt; }
    public synchronized int getTurn() { return turn; }
    public synchronized long getTurnAt() { return turnAt; }
    public synchronized long getLinkLast() { return linkLast; }
    public synchronized long getLastSeq() { return lastSeq; }
    public synchronized long getEpisode() { return episode; }
    public synchronized long getEpisodeStart() { return episodeStart; }
    public synchronized long getLastDecisionAt() { return lastDecisionAt; }
    public synchronized long getLastReleaseAt() { return lastReleaseAt; }
    public synchronized long getSignalChangedAt() { return signalChangedAt; }
    public synchronized long getDecisionCount() { return decisionCount; }
    public synchronized long getBlockCount() { return blockCount; }
    public synchronized long getGateMisses() { return gateMisses; }

    public synchronized boolean isLinkAlive(long now) { return linkAlive(now); }
    public synchronized boolean isSpeedFresh(long now) {
        if (!speedKnown()) return false;
        long age = now - speedAt;
        return age >= 0 && age <= SPEED_FRESH_MS;
    }
}
