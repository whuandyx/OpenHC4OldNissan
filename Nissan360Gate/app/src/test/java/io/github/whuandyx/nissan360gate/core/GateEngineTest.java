package io.github.whuandyx.nissan360gate.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class GateEngineTest {
    private static final long T = 100000L;
    private static final long FRESH = GateEngine.SPEED_FRESH_MS;

    private static GateEngine engine(String mode, int threshold, boolean calibrated) {
        GateEngine e = new GateEngine();
        e.setConfig(new GateConfig(mode, threshold, calibrated));
        e.initializeSignal(false, T);
        return e;
    }

    private static void feed(GateEngine e, long now, int speed, int gear, int turn) {
        e.onTelemetry(1, "G", gear, now, now);
        e.onTelemetry(2, "T", turn, now, now);
        e.onTelemetry(3, "S", speed, now, now);
        e.onTelemetry(4, "H", 0, now, now);
    }

    private static void feedSpeed(GateEngine e, long now, int speed) {
        e.onTelemetry(3, "S", speed, now, now);
        e.onTelemetry(4, "H", 0, now, now);
    }

    private static void heartbeat(GateEngine e, long now) {
        e.onTelemetry(9, "H", 0, now, now);
    }

    @Test
    public void speedAboveThresholdBlocksWithoutAnyGearOrTurn() {
        GateEngine ok = engine(GateConfig.MODE_ARMED, 20, true);
        feedSpeed(ok, T + 1, 21);
        ok.onSignal(true, T + 2);
        assertTrue(ok.shouldBlock(T + 3));
        assertEquals("speed_above_threshold", ok.getReason());
        assertEquals(1, ok.getDecisionCount());
        assertEquals(1, ok.getBlockCount());

        GateEngine equal = engine(GateConfig.MODE_ARMED, 20, true);
        feedSpeed(equal, T + 1, 20);
        equal.onSignal(true, T + 2);
        assertFalse(equal.shouldBlock(T + 3));
        assertEquals("speed_not_above_threshold", equal.getReason());

        GateEngine low = engine(GateConfig.MODE_ARMED, 20, true);
        feedSpeed(low, T + 1, 5);
        low.onSignal(true, T + 2);
        assertFalse(low.shouldBlock(T + 3));
        assertEquals("speed_not_above_threshold", low.getReason());
    }

    @Test
    public void gearAndTurnTelemetryNeverChangesTheDecision() {
        GateEngine e = engine(GateConfig.MODE_ARMED, 20, true);
        feedSpeed(e, T + 1, 80);
        e.onSignal(true, T + 2);
        assertTrue(e.shouldBlock(T + 3));

        // Old design allowed a real R gear and required an active turn light.
        // The new rule is speed-only: these diagnostic values must not release
        // or bypass a speed decision.
        e.onTelemetry(5, "G", 2, T + 20, T + 20);
        assertTrue("gear 2 no longer bypasses the speed rule", e.shouldBlock(T + 21));
        e.onTelemetry(6, "T", 0, T + 22, T + 22);
        assertTrue("turn off no longer releases the block", e.shouldBlock(T + 23));
        assertEquals("speed_above_threshold", e.getReason());
    }

    @Test
    public void everyMissingOrUnsafeInputFailsOpen() {
        GateEngine e1 = engine(GateConfig.MODE_ARMED, 20, true);
        e1.onSignal(true, T + 2);
        assertFalse("no telemetry at all", e1.shouldBlock(T + 3));
        assertEquals("link_dead", e1.getReason());

        GateEngine e2 = engine(GateConfig.MODE_ARMED, 20, false);
        feedSpeed(e2, T + 1, 80);
        e2.onSignal(true, T + 2);
        assertFalse("uncalibrated speed never blocks", e2.shouldBlock(T + 3));
        assertEquals("speed_uncalibrated", e2.getReason());

        GateEngine e3 = engine(GateConfig.MODE_ARMED, 20, true);
        heartbeat(e3, T + 1);
        e3.onSignal(true, T + 2);
        assertFalse("no speed sample", e3.shouldBlock(T + 3));
        assertEquals("speed_unknown", e3.getReason());

        GateEngine e4 = engine(GateConfig.MODE_ARMED, 20, true);
        feedSpeed(e4, T + 1, 251);
        e4.onSignal(true, T + 2);
        assertFalse("speed above 250 is invalid", e4.shouldBlock(T + 3));
        assertEquals("speed_invalid", e4.getReason());

        GateEngine e5 = engine(GateConfig.MODE_ARMED, 20, true);
        feedSpeed(e5, T + 1, 80);
        heartbeat(e5, T + 1 + FRESH + 1);
        e5.onSignal(true, T + 1 + FRESH + 2);
        assertFalse("stale speed", e5.shouldBlock(T + 1 + FRESH + 3));
        assertEquals("speed_stale", e5.getReason());
    }

    @Test
    public void shadowEvaluatesWouldBlockAndOffNeverBlocks() {
        GateEngine shadow = engine(GateConfig.MODE_SHADOW, 20, true);
        feedSpeed(shadow, T + 1, 80);
        shadow.onSignal(true, T + 2);
        assertFalse(shadow.shouldBlock(T + 3));
        assertEquals("would_block_speed_above_threshold", shadow.getReason());
        assertEquals(0, shadow.getBlockCount());
        assertEquals(1, shadow.getDecisionCount());

        GateEngine shadowLow = engine(GateConfig.MODE_SHADOW, 20, true);
        feedSpeed(shadowLow, T + 1, 20);
        shadowLow.onSignal(true, T + 2);
        assertFalse(shadowLow.shouldBlock(T + 3));
        assertEquals("speed_not_above_threshold", shadowLow.getReason());

        GateEngine off = engine(GateConfig.MODE_OFF, 20, true);
        feedSpeed(off, T + 1, 80);
        off.onSignal(true, T + 2);
        assertFalse(off.shouldBlock(T + 3));
        assertEquals("mode_OFF", off.getReason());
    }

    @Test
    public void verdictIsFixedForEpisodeAndSpeedDropDoesNotRestore() {
        GateEngine e = engine(GateConfig.MODE_ARMED, 20, true);
        feedSpeed(e, T + 1, 80);
        e.onSignal(true, T + 2);
        assertTrue(e.shouldBlock(T + 3));

        // Speed drops while blocked: keep the original BLOCK, do not show.
        e.onTelemetry(5, "S", 5, T + 50, T + 50);
        e.onSignal(true, T + 60); // 200ms retry style duplicate
        assertTrue(e.shouldBlock(T + 61));
        assertEquals(1, e.getDecisionCount());

        // Speed rises again inside the same episode: still the original verdict.
        e.onTelemetry(6, "S", 90, T + 70, T + 70);
        assertTrue(e.shouldBlock(T + 71));

        e.onSignal(false, T + 72);
        assertFalse(e.shouldBlock(T + 73));
        assertEquals("idle", e.getReason());
    }

    @Test
    public void gateMissReleasesBlock() {
        GateEngine miss = engine(GateConfig.MODE_ARMED, 20, true);
        feedSpeed(miss, T + 1, 80);
        miss.onSignal(true, T + 2);
        miss.onGateMiss(T + 3);
        assertFalse(miss.shouldBlock(T + 4));
        assertEquals("gate_miss", miss.getReason());
        assertEquals(1, miss.getGateMisses());
    }

    @Test
    public void speedEvidenceStalenessReleasesBlock() {
        GateEngine e = engine(GateConfig.MODE_ARMED, 20, true);
        feedSpeed(e, T + 1, 80);
        e.onSignal(true, T + 2);
        assertTrue(e.shouldBlock(T + 3));

        // Turn telemetry is no longer a decision input.
        e.onTelemetry(5, "T", 0, T + 100, T + 100);
        assertTrue(e.shouldBlock(T + 101));

        // Keep the AutoCore link heartbeat alive but let the speed sample age
        // beyond SPEED_FRESH_MS: the episode must fail open.
        long late = T + 1 + FRESH + 1;
        heartbeat(e, late);
        assertFalse(e.shouldBlock(late + 1));
        assertEquals("release_speed_stale", e.getReason());
    }

    @Test
    public void firstAttachIsAlwaysAllowedUntilCleanInactiveEdge() {
        GateEngine unknown = new GateEngine();
        unknown.setConfig(new GateConfig(GateConfig.MODE_ARMED, 20, true));
        feedSpeed(unknown, T + 1, 80);
        unknown.onSignal(true, T + 2);
        assertFalse(unknown.shouldBlock(T + 3));
        assertEquals("attach_unknown", unknown.getReason());
        unknown.onSignal(false, T + 4);
        feedSpeed(unknown, T + 5, 80);
        unknown.onSignal(true, T + 6);
        assertTrue(unknown.shouldBlock(T + 7));

        GateEngine active = new GateEngine();
        active.setConfig(new GateConfig(GateConfig.MODE_ARMED, 20, true));
        active.initializeSignal(true, T);
        feedSpeed(active, T + 1, 80);
        active.onSignal(true, T + 2);
        assertFalse(active.shouldBlock(T + 3));

        GateEngine e = engine(GateConfig.MODE_ARMED, 20, true);
        feedSpeed(e, T + 1, 80);
        e.onSignal(true, T + 2);
        e.onSignal(false, T + 3);
        feedSpeed(e, T + 4, 90);
        e.onSignal(true, T + 5);
        assertTrue(e.shouldBlock(T + 6));
    }

    @Test
    public void realCarCaptureShapeBlocksAt46AndAllowsStaleParkedTrigger() {
        // 2027-01-02: AUTO_SPEED=46 at 10:21:31.010, REVERSE trigger at
        // 10:21:31.700 (690 ms later). The 5 s freshness window must still
        // consider it fresh and suppress it.
        GateEngine moving = engine(GateConfig.MODE_ARMED, 20, true);
        feedSpeed(moving, T, 46);
        moving.onSignal(true, T + 690);
        assertTrue(moving.shouldBlock(T + 691));
        assertEquals("speed_above_threshold", moving.getReason());

        // Observed 4 s gap between speed frames while moving: still fresh at
        // 4 s, stale only after the 5 s window.
        heartbeat(moving, T + 4000);
        assertTrue(moving.shouldBlock(T + 4001));
        heartbeat(moving, T + 5001);
        assertFalse(moving.shouldBlock(T + 5002));
        assertTrue(moving.getReason().startsWith("release_"));

        // Trigger at 10:25:12.500 with the last speed (0) from 10:22:45:
        // parked and stale -> fail open, so real reverse is not suppressed.
        GateEngine parked = engine(GateConfig.MODE_ARMED, 20, true);
        feedSpeed(parked, T + 0, 0);
        heartbeat(parked, T + 147000);
        parked.onSignal(true, T + 147500);
        assertFalse(parked.shouldBlock(T + 147501));
        assertEquals("speed_stale", parked.getReason());
    }

    @Test
    public void thresholdConfigIsClampedAndRoundTrips() {
        GateConfig c = new GateConfig("armed", 5, true);
        assertEquals("ARMED", c.mode);
        assertEquals(20, c.thresholdKmh);
        assertEquals(250, new GateConfig("SHADOW", 999, false).thresholdKmh);
        assertEquals(30, new GateConfig("ARMED", 31, true).thresholdKmh);
        assertEquals(35, new GateConfig("ARMED", 33, true).thresholdKmh);
        assertEquals(250, new GateConfig("ARMED", 248, true).thresholdKmh);
        GateConfig parsed = GateConfig.parse("version=1\nmode=ARMED\nthreshold=31\nspeed_calibrated=1\n");
        assertEquals("ARMED", parsed.mode);
        assertEquals(30, parsed.thresholdKmh);
        assertTrue(parsed.speedCalibrated);
        assertEquals("ARMED", GateConfig.parse(parsed.format()).mode);
        assertEquals(30, GateConfig.parse(parsed.format()).thresholdKmh);
        assertTrue(GateConfig.parse(parsed.format()).speedCalibrated);
        assertEquals("OFF", GateConfig.parse("version=99\nmode=ARMED\nthreshold=31\nspeed_calibrated=1\n").mode);
        assertEquals("OFF", GateConfig.parse("garbage").mode);
    }
}
