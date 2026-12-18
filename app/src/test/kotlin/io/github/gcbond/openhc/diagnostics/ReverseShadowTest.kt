package io.github.gcbond.openhc.diagnostics

import kotlin.test.*

class ReverseShadowTest {
    @Test fun onlyNewEdgesReadSpeed() {
        val state = ReverseShadow(false)
        assertEquals("would_block", state.event(true) { ReverseShadow.decide(21, 3) })
        assertEquals("repeat", state.event(true) { fail() })
        assertEquals("off", state.event(false) { fail() })
        assertEquals("would_allow", state.event(true) { ReverseShadow.decide(20, 3) })
    }

    @Test fun uncertainAttachAndInvalidReadFailOpen() {
        assertEquals("decision=allow_unknown", ReverseShadow(null).event(true) { fail() })
        assertEquals("repeat", ReverseShadow(true).event(true) { fail() })
        for (v in listOf(null,-1,65535)) assertEquals("allow_unknown", ReverseShadow.decide(v, 1))
        assertEquals("allow_unknown", ReverseShadow.decide(24, 501))
        assertEquals("would_allow", ReverseShadow.decide(0, 2))
    }
}
