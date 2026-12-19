package io.github.gcbond.openhc.diagnostics

import kotlin.test.*

class ReverseShadowTest {
    @Test fun fastCachedHighSpeedCannotProveFreshness() {
        fun checkFail(source: Long?, reason: String, now: Long = 1001, status: String = "ok", raw: Int? = 88) {
            assertContains(ReverseShadow.evaluate(raw, status, 1000, now, source, 20),
                "decision=allow_unknown reason=$reason")
        }
        checkFail(null, "source_unknown")
        checkFail(500, "source_stale")
        checkFail(-1, "source_invalid")
        checkFail(1001, "source_invalid")
        checkFail(1000, "clock_invalid", now = 999)
        checkFail(1000, "timeout", now = 1501)
        checkFail(1000, "timeout", status = "timeout")
        for (s in listOf("busy","error","permission_denied","missing_service","interrupted"))
            checkFail(1000, "read_failed", status = s)
        for (v in listOf(null, -1, 251)) checkFail(1000, "invalid_speed", raw = v)
    }

    @Test fun verifiedSampleRequiresBothAgeAndThreshold() {
        assertContains(ReverseShadow.evaluate(30,"ok",1000,1100,600,30), "decision=would_allow")
        assertContains(ReverseShadow.evaluate(31,"ok",1000,1100,600,30), "decision=would_block")
        assertContains(ReverseShadow.evaluate(31,"ok",1000,1101,600,30), "reason=source_stale")
    }

    @Test fun stalledReadDoesNotQueueMoreWorkOrReturnLateSpeed() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val reader = ReverseSpeedReader {
            entered.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            ReverseSpeedReader.Sample("ok", 90)
        }
        try {
            assertEquals("timeout", reader.sample(0).status)
            assertEquals("timeout", reader.sample(100).status)
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(ReverseSpeedReader.Sample("busy", null), reader.sample(100))
        } finally { release.countDown() }
        assertEquals("error", ReverseSpeedReader { error("binder") }.sample(1000).status)
    }
    @Test fun lateAttachAtHighSpeedKeepsExistingPictureUntilOff() {
        val state = ReverseShadow(null)
        assertEquals("decision=keep_visible speed_raw=80", state.attach(true) { "speed_raw=80" })
        assertEquals("repeat", state.callback(true, true) { fail() })
        assertEquals("off", state.callback(false, true) { fail() })
        assertEquals("would_block", state.callback(true, true) { ReverseShadow.simulate(80, 1, 30) })
    }

    @Test fun overlapAndUnknownSnapshotCannotTriggerHighSpeedDecision() {
        val state = ReverseShadow(null)
        assertEquals("idle", state.attach(false) { fail() })
        assertEquals("registration_race decision=allow_unknown", state.callback(true, false) { fail() })
        assertEquals("decision=allow_unknown", state.callback(true, true) { fail() })
        assertEquals("decision=allow_unknown", state.attach(null) { fail() })
        assertEquals("off", state.callback(false, true) { fail() })
        assertEquals("would_allow", state.callback(true, true) { ReverseShadow.simulate(20, 1) })
    }
    @Test fun configuredLimitHasAFloorAndOnlyAppliesOnNewTriggers() {
        assertEquals("would_allow", ReverseShadow.simulate(20, 0, 0))
        assertEquals("would_allow", ReverseShadow.simulate(30, 0, 30))
        assertEquals("would_block", ReverseShadow.simulate(31, 0, 30))
        val state = ReverseShadow(false)
        assertEquals("would_allow", state.event(true) { ReverseShadow.simulate(21, 1, 30) })
        assertEquals("repeat", state.event(true) { fail() })
        state.event(false) { fail() }
        assertEquals("would_block", state.event(true) { ReverseShadow.simulate(21, 1, 20) })
    }
    @Test fun onlyNewEdgesReadSpeed() {
        val state = ReverseShadow(false)
        assertEquals("would_block", state.event(true) { ReverseShadow.simulate(21, 3) })
        assertEquals("repeat", state.event(true) { fail() })
        assertEquals("off", state.event(false) { fail() })
        assertEquals("would_allow", state.event(true) { ReverseShadow.simulate(20, 3) })
    }

    @Test fun uncertainAttachAndInvalidReadFailOpen() {
        assertEquals("decision=allow_unknown", ReverseShadow(null).event(true) { fail() })
        assertEquals("repeat", ReverseShadow(true).event(true) { fail() })
        for (v in listOf(null,-1,65535)) assertEquals("allow_unknown", ReverseShadow.simulate(v, 1))
        assertEquals("allow_unknown", ReverseShadow.simulate(24, 501))
        assertEquals("would_allow", ReverseShadow.simulate(0, 2))
    }
}
