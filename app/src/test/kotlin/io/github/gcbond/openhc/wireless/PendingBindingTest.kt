package io.github.gcbond.openhc.wireless

import kotlin.test.*

class PendingBindingTest {
    @Test fun onlyTheExactNewOwnerRetainsTheBinding() {
        val pending = Any()
        val released = mutableListOf<Any>()
        var active: Any? = null
        withPendingBinding(pending, { active }, { released.add(it) }) { active = pending }
        assertTrue(released.isEmpty())
        val stale = Any()
        withPendingBinding(stale, { active }, { released.add(it) }) {}
        assertEquals(listOf(stale), released)
    }

    @Test fun exceptionAndEarlyReturnReleaseOnce() {
        val pending = Any()
        var count = 0
        fun rejected() {
            withPendingBinding(pending, { null }, { count++ }) { return }
        }
        rejected()
        assertEquals(1, count)
        assertFailsWith<IllegalStateException> {
            withPendingBinding(pending, { null }, { count++ }) { error("failed") }
        }
        assertEquals(2, count)
    }
}
