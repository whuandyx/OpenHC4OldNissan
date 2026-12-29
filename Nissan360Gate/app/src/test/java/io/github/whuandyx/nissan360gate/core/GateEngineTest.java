package io.github.whuandyx.nissan360gate.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class GateEngineTest {
    private static final long T = 100000L;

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

    @Test
    public void blockRequiresAboveThresholdAndNonReverseTurnTrigger() {
        GateEngine ok = engine(GateConfig.MODE_ARMED, 20, true);
        feed(ok, T + 1, 21, 4, 1);
        ok.onSignal(true, T + 2);
        assertTrue(ok.shouldBlock(T + 3));
        assertEquals("turn_above_threshold", ok.getReason());
        assertEquals(1, ok.getDecisionCount());
        assertEquals(1, ok.getBlockCount());

        GateEngine equal = engine(GateConfig.MODE_ARMED, 20, true);
        feed(equal, T + 1, 20, 4, 1);
        equal.onSignal(true, T + 2);
        assertFalse(equal.shouldBlock(T + 3));
        assertEquals("speed_not_above_threshold", equal.getReason());
    }

    @Test
    public void everyMissingOrUnsafeInputFailsOpen() {
        GateEngine e1 = engine(GateConfig.MODE_ARMED, 20, true);
        feed(e1, T + 1, 80, 2, 1);
        e1.onSignal(true, T + 2);
        assertFalse("real R always allowed", e1.shouldBlock(T + 3));

        GateEngine e2 = engine(GateConfig.MODE_ARMED, 20, true);
        feed(e2, T + 1, 80, 0, 1);
        e2.onSignal(true, T + 2);
        assertFalse("gear 0 means unknown", e2.shouldBlock(T + 3));

        GateEngine e3 = engine(GateConfig.MODE_ARMED, 20, true);
        feed(e3, T + 1, 80, 4, 0);
        e3.onSignal(true, T + 2);
        assertFalse("turn off is not a turn trigger", e3.shouldBlock(T + 3));

        GateEngine e4 = engine(GateConfig.MODE_ARMED, 20, false);
        feed(e4, T + 1, 80, 4, 1);
        e4.onSignal(true, T + 2);
        assertFalse("uncalibrated speed never blocks", e4.shouldBlock(T + 3));

        GateEngine e5 = engine(GateConfig.MODE_ARMED, 20, true);
        e5.onSignal(true, T + 2);
        assertFalse("no telemetry at all", e5.shouldBlock(T + 3));

        GateEngine e6 = engine(GateConfig.MODE_ARMED, 20, true);
        feed(e6, T + 1, 80, 4, 1);
        e6.onSignal(true, T + 600);
        assertFalse("stale speed", e6.shouldBlock(T + 601));
        assertEquals("speed_stale", e6.getReason());
    }

    @Test
    public void shadowAndOffNeverBlock() {
        GateEngine shadow = engine(GateConfig.MODE_SHADOW, 20, true);
        feed(shadow, T + 1, 80, 4, 1);
        shadow.onSignal(true, T + 2);
        assertFalse(shadow.shouldBlock(T + 3));
        assertEquals("mode_SHADOW", shadow.getReason());

        GateEngine off = engine(GateConfig.MODE_OFF, 20, true);
        feed(off, T + 1, 80, 4, 1);
        off.onSignal(true, T + 2);
        assertFalse(off.shouldBlock(T + 3));
    }

    @Test
    public void verdictIsFixedForEpisodeAndSpeedDropDoesNotRestore() {
        GateEngine e = engine(GateConfig.MODE_ARMED, 20, true);
        feed(e, T + 1, 80, 4, 1);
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
    public void realRGearOrGateMissReleasesBlock() {
        GateEngine e = engine(GateConfig.MODE_ARMED, 20, true);
        feed(e, T + 1, 80, 4, 1);
        e.onSignal(true, T + 2);
        assertTrue(e.shouldBlock(T + 3));
        e.onTelemetry(5, "G", 2, T + 20, T + 20);
        assertFalse(e.shouldBlock(T + 21));
        assertTrue(e.getReason().startsWith("release_gear_r"));

        GateEngine miss = engine(GateConfig.MODE_ARMED, 20, true);
        feed(miss, T + 1, 80, 4, 1);
        miss.onSignal(true, T + 2);
        miss.onGateMiss(T + 3);
        assertFalse(miss.shouldBlock(T + 4));
        assertEquals("gate_miss", miss.getReason());
        assertEquals(1, miss.getGateMisses());
    }

    @Test
    public void evidenceStalenessReleasesBlockButTurnOffDoesNot() {
        GateEngine e = engine(GateConfig.MODE_ARMED, 20, true);
        feed(e, T + 1, 80, 4, 1);
        e.onSignal(true, T + 2);
        assertTrue(e.shouldBlock(T + 3));
        // Turn light goes off while the shared display signal is still active
        // (the 360 host keeps it for ~3s). We must NOT pop the window.
        e.onTelemetry(5, "T", 0, T + 100, T + 100);
        assertTrue("turn ending is not a reason to show the window", e.shouldBlock(T + 101));
        // No fresh speed source within SPEED_FRESH_MS -> source invalid -> allow.
        assertFalse(e.shouldBlock(T + 600));
        assertTrue(e.getReason().startsWith("release_"));
    }

    @Test
    public void firstAttachIsAlwaysAllowedUntilCleanInactiveEdge() {
        GateEngine unknown = new GateEngine();
        unknown.setConfig(new GateConfig(GateConfig.MODE_ARMED, 20, true));
        feed(unknown, T + 1, 80, 4, 1);
        unknown.onSignal(true, T + 2);
        assertFalse(unknown.shouldBlock(T + 3));
        assertEquals("attach_unknown", unknown.getReason());
        unknown.onSignal(false, T + 4);
        feed(unknown, T + 5, 80, 4, 1);
        unknown.onSignal(true, T + 6);
        assertTrue(unknown.shouldBlock(T + 7));

        GateEngine active = new GateEngine();
        active.setConfig(new GateConfig(GateConfig.MODE_ARMED, 20, true));
        active.initializeSignal(true, T);
        feed(active, T + 1, 80, 4, 1);
        active.onSignal(true, T + 2);
        assertFalse(active.shouldBlock(T + 3));

        GateEngine e = engine(GateConfig.MODE_ARMED, 20, true);
        feed(e, T + 1, 80, 4, 1);
        e.onSignal(true, T + 2);
        e.onSignal(false, T + 3);
        feed(e, T + 4, 90, 4, 1);
        e.onSignal(true, T + 5);
        assertTrue(e.shouldBlock(T + 6));
    }

    @Test
    public void thresholdConfigIsClampedAndRoundTrips() {
        GateConfig c = new GateConfig("armed", 5, true);
        assertEquals("ARMED", c.mode);
        assertEquals(20, c.thresholdKmh);
        assertEquals(250, new GateConfig("SHADOW", 999, false).thresholdKmh);
        GateConfig parsed = GateConfig.parse("version=1\nmode=ARMED\nthreshold=31\nspeed_calibrated=1\n");
        assertEquals("ARMED", parsed.mode);
        assertEquals(31, parsed.thresholdKmh);
        assertTrue(parsed.speedCalibrated);
        assertEquals("ARMED", GateConfig.parse(parsed.format()).mode);
        assertEquals(31, GateConfig.parse(parsed.format()).thresholdKmh);
        assertTrue(GateConfig.parse(parsed.format()).speedCalibrated);
        assertEquals("OFF", GateConfig.parse("version=99\nmode=ARMED\nthreshold=31\nspeed_calibrated=1\n").mode);
        assertEquals("OFF", GateConfig.parse("garbage").mode);
    }
}
