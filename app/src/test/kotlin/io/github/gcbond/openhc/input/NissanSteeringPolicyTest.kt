package io.github.gcbond.openhc.input

import io.github.gcbond.openhc.platform.media.MediaKeyForwarder.Command
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NissanSteeringPolicyTest {
    @Test fun shortPressMatchesTheOriginalNissanPlayer() {
        val p = NissanSteeringPolicy()
        assertNull(p.onKey(26, 4))
        assertEquals(Command.PREVIOUS, p.onKey(26, 1))
        assertNull(p.onKey(27, 4))
        assertEquals(Command.NEXT, p.onKey(27, 1))
    }

    @Test fun previousLongPressTogglesOnlyOnceEvenWhenPaused() {
        for (focus in listOf(true, false)) {
            val p = NissanSteeringPolicy()
            assertNull(p.onKey(26, 4, focus))
            repeat(5) { assertNull(p.onKey(26, 3, focus)) }
            assertEquals(Command.PLAY_PAUSE, p.onKey(26, 2, focus))
            assertNull(p.onKey(26, 1, focus))
            p.onKey(26, 4, focus)
            assertEquals(Command.PLAY_PAUSE, p.onKey(26, 2, focus))
            p.onKey(26, 4, focus)
            assertEquals(if (focus) Command.PREVIOUS else null, p.onKey(26, 1, focus))
        }
    }

    @Test fun longDownWithShortReleaseIsNotPreviousAndDoesNotLeak() {
        val p = NissanSteeringPolicy()
        p.onKey(26, 4)
        p.onKey(26, 3)
        p.onKey(26, 4)
        assertEquals(Command.PLAY_PAUSE, p.onKey(26, 1))
        p.onKey(27, 4, false)
        assertNull(p.onKey(27, 1, false))
        assertNull(NissanSteeringPolicy().onKey(26, 2))
    }

    @Test fun longPressAndRepeatedDownOnlySwitchOnceOnRelease() {
        val p = NissanSteeringPolicy()
        repeat(3) { assertNull(p.onKey(27, 4)) }
        repeat(20) { assertNull(p.onKey(27, 3)) }
        assertEquals(Command.NEXT, p.onKey(27, 2))
        assertNull(p.onKey(27, 2))
        assertNull(p.onKey(27, 1))
    }

    @Test fun oldReleaseAndMidHoldAfterListenerStartsDoNotSwitch() {
        val p = NissanSteeringPolicy()
        assertNull(p.onKey(26, 1))
        assertNull(p.onKey(26, 3))
        assertNull(p.onKey(26, 2))
    }

    @Test fun UnsupportedKeysAndActionsDoNotGenerateMediaCommands() {
        val p = NissanSteeringPolicy()
        for (key in listOf(0, 24, 25, 28, 30, 31, 32, 43, 87, 88)) {
            assertNull(p.onKey(key, 4)); assertNull(p.onKey(key, 1))
        }
        assertNull(p.onKey(27, 0)); assertNull(p.onKey(27, 1))
    }

    @Test fun separatePressesRemainSeparateAndNewConnectionDoesNotInheritHeldKeys() {
        val p = NissanSteeringPolicy()
        repeat(3) { p.onKey(27, 4); assertEquals(Command.NEXT, p.onKey(27, 1)) }
        p.onKey(26, 4)
        assertNull(NissanSteeringPolicy().onKey(26, 1))
        assertEquals(Command.PREVIOUS, p.onKey(26, 1))
    }
}
