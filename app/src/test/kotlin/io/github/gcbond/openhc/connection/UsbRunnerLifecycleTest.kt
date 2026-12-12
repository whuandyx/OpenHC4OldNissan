package io.github.gcbond.openhc.connection

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class UsbRunnerLifecycleTest {
    @Test fun lateAndDuplicateCallbacksCannotCreateRunners() {
        val gate = UsbRunnerLifecycle<Any>()
        var creates = 0
        var launches = 0
        val runner = Any()
        assertFalse(gate.start({ false }, { creates++; runner }, { launches++ }))
        assertTrue(gate.start({ true }, { creates++; runner }, { launches++ }))
        assertFalse(gate.start({ true }, { creates++; Any() }, { launches++ }))
        var tearingDown = false
        assertSame(runner, gate.stop { tearingDown = true })
        assertTrue(tearingDown)
        // 即使后续 callback 的外部状态误报可用，关闭后的闸门也不能复活。
        assertFalse(gate.start({ true }, { creates++; Any() }, { launches++ }))
        assertEquals(1, creates)
        assertEquals(1, launches)
    }

    @Test fun teardownBeforeReadyPreventsEvenConstruction() {
        val gate = UsbRunnerLifecycle<Any>()
        gate.stop {}
        assertFalse(gate.start({ true }, { error("不能创建") }, { error("不能启动") }))
    }

    @Test fun stopRacingWithCreationWaitsForLaunchAndReturnsOwnedRunner() {
        val gate = UsbRunnerLifecycle<Any>()
        val creating = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val stopping = CountDownLatch(1)
        val result = AtomicReference<Any?>()
        val failure = AtomicReference<Throwable?>()
        val runner = Any()
        var launched = false
        val readyThread = Thread {
            try {
                gate.start({ true }, {
                    creating.countDown(); check(proceed.await(3, TimeUnit.SECONDS)); runner
                }, { launched = true })
            } catch (t: Throwable) { failure.set(t) }
        }
        val stopThread = Thread {
            try {
                stopping.countDown()
                result.set(gate.stop { check(launched) })
            } catch (t: Throwable) { failure.set(t) }
        }
        try {
            readyThread.start()
            assertTrue(creating.await(2, TimeUnit.SECONDS))
            stopThread.start()
            assertTrue(stopping.await(2, TimeUnit.SECONDS))
            proceed.countDown()
            readyThread.join(3000); stopThread.join(3000)
            assertFalse(readyThread.isAlive || stopThread.isAlive)
            assertEquals(null, failure.get())
            assertSame(runner, result.get())
            assertFalse(gate.start({ true }, { Any() }, {}))
        } finally { proceed.countDown(); readyThread.join(3000); if (stopThread.isAlive) stopThread.join(3000) }
    }

    @Test fun partiallyFailedLaunchStillBelongsToTeardown() {
        val gate = UsbRunnerLifecycle<Any>()
        val runner = Any()
        assertFailsWith<IllegalStateException> { gate.start({ true }, { runner }, { error("启动到一半") }) }
        assertSame(runner, gate.stop {})
        assertFalse(gate.start({ true }, { Any() }, {}))
    }
}
