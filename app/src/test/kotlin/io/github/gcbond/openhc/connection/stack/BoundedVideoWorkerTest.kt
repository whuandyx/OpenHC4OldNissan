package io.github.gcbond.openhc.connection.stack

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BoundedVideoWorkerTest {
    @Test fun closeTimeoutAndZeroWaitDoNotReportAStillRunningWorkerAsReleased() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = BoundedVideoWorker("video-timeout-test")
        val waiter = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            worker.offer(1, { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }, {})
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            worker.close()
            assertFalse(waiter.submit<Boolean> { worker.awaitReleased(0) }.get(1, TimeUnit.SECONDS))
            assertFalse(worker.awaitReleased(10))
            assertFalse(worker.isTerminated)
            release.countDown()
            assertTrue(worker.awaitReleased(3000))
            assertTrue(worker.isTerminated)
        } finally { release.countDown(); worker.close(); waiter.shutdownNow() }
    }

    @Test fun completionCallbackFailureClosesQueueAndReportsTheFailure() {
        val error = IllegalStateException("completion failed")
        val reported = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val notified = CountDownLatch(1)
        val worker = BoundedVideoWorker("video-callback-failure", onUnexpectedFailure = {
            reported.set(it); notified.countDown()
        })
        try {
            worker.offer(1, {}, { throw error })
            assertTrue(notified.await(2, TimeUnit.SECONDS))
            assertTrue(worker.awaitReleased(3000))
            assertEquals(error, reported.get())
            assertFalse(worker.offer(1, {}, {}))
            assertFalse(worker.fence {})
        } finally { worker.close() }
    }

    @Test fun throwableFromProcessingCannotLeaveAnOpenDeadQueue() {
        val error = AssertionError("parser failed")
        val reported = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val notified = CountDownLatch(1)
        val worker = BoundedVideoWorker("video-throwable-test", onUnexpectedFailure = {
            reported.set(it); notified.countDown()
        })
        try {
            worker.offer(1, { throw error }, { error("不能正常完成") })
            assertTrue(notified.await(2, TimeUnit.SECONDS))
            assertTrue(worker.awaitReleased(3000))
            assertEquals(error, reported.get())
            assertFalse(worker.offer(1, {}, {}))
            assertFalse(worker.fence {})
        } finally { worker.close() }
    }
    @Test fun dataAndEofStayInOrderAndBudgetIncludesInFlightData() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val order = Collections.synchronizedList(mutableListOf<Int>())
        val worker = BoundedVideoWorker("video-test", maxBytes = 4, maxTasks = 2)
        try {
            assertTrue(worker.offer(2, {
                entered.countDown(); check(release.await(3, TimeUnit.SECONDS)); order += 1
            }, { assertEquals(null, it) }))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(worker.offer(2, { order += 2 }, {}))
            assertFalse(worker.offer(1, { error("不能执行超限字节") }, {}))
            assertTrue(worker.fence { order += 3; finished.countDown() })
            release.countDown()
            assertTrue(finished.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(1, 2, 3), order.toList())
        } finally { release.countDown(); worker.close(); assertTrue(worker.awaitReleased(3000)) }
    }

    @Test fun closeDiscardsQueuedWorkAndSuppressesLateCompletion() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val worker = BoundedVideoWorker("video-stop-test")
        try {
            worker.offer(1, { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }, { calls += "late" })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            worker.offer(1, { calls += "old" }, {})
            worker.close()
            assertFalse(worker.offer(1, {}, {}))
            release.countDown()
            assertTrue(worker.awaitReleased(3000))
            assertEquals(emptyList(), calls.toList())
        } finally { release.countDown(); worker.close() }
    }

    @Test fun processingFailureReportsOnceAndStopsQueuedParsing() {
        val failure = IllegalStateException("bad frame")
        val result = java.util.concurrent.atomic.AtomicReference<Exception?>()
        val done = CountDownLatch(1)
        val worker = BoundedVideoWorker("video-error-test")
        try {
            assertTrue(worker.offer(1, { throw failure }, { result.set(it); done.countDown() }))
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertTrue(worker.awaitReleased(3000))
            assertEquals(failure, result.get())
            assertFalse(worker.offer(1, {}, {}))
        } finally { worker.close() }
    }
}
