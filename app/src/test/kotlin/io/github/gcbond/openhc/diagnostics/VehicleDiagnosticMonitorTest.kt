package io.github.gcbond.openhc.diagnostics

import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

class VehicleDiagnosticMonitorTest {
    private fun valid(raw: Int) = mapOf("speed_status" to "ok", "speed_raw" to raw.toString(), "speed_unit" to "unknown")
    private fun LinkedBlockingQueue<String>.sample(contains: String = "source=app"): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            val line = poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (line.startsWith("vehicle_probe ") && line.contains(contains)) return line
        }
        fail("采样结果未返回")
    }

    @Test fun lateResultFromStoppedSessionCannotBePublishedInNewSession() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val calls = AtomicInteger(); val output = LinkedBlockingQueue<String>()
        val display = LinkedBlockingQueue<String>()
        VehicleDiagnosticMonitor(read = {
            val call = calls.incrementAndGet()
            if (call == 1) { entered.countDown(); release.await(2, TimeUnit.SECONDS) }
            valid(call)
        }, emit = { output.add(it) }, periodMs = 10,
            onSample = { values, _ -> display.add(values.getValue("speed_raw")) }).use { monitor ->
            assertEquals(0, calls.get())
            monitor.setActive(true); assertTrue(entered.await(2, TimeUnit.SECONDS))
            monitor.setActive(false); monitor.setActive(true); release.countDown()
            val sample = output.sample()
            assertTrue(sample.contains("speed_raw=2"), sample)
            assertFalse(output.any { it.startsWith("vehicle_probe ") && it.contains("speed_raw=1 ") })
            assertEquals("2", display.poll(2, TimeUnit.SECONDS))
            assertFalse(display.contains("1"))
            monitor.setActive(false)
        }
    }

    @Test fun blockedBinderDoesNotSpawnReplacementReadsAndDoesNotBlockStop() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val calls = AtomicInteger(); val output = LinkedBlockingQueue<String>()
        VehicleDiagnosticMonitor(read = {
            calls.incrementAndGet(); entered.countDown(); release.await(2, TimeUnit.SECONDS); valid(30)
        }, emit = { output.add(it) }, periodMs = 10, timeoutMs = 30).use { monitor ->
            monitor.setActive(true); assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(output.sample("status=timeout").contains("status=timeout"))
            assertEquals(1, calls.get())
            monitor.setActive(false); monitor.setActive(true)
            assertEquals(1, calls.get())
            monitor.setActive(false); release.countDown()
        }
    }

    @Test fun unavailableServicesBackOffRatherThanPollingAtNormalRate() {
        val time = AtomicLong(100)
        val output = LinkedBlockingQueue<String>()
        val reads = AtomicInteger()
        val second = CountDownLatch(1)
        val beforeDeadline = CountDownLatch(3)
        VehicleDiagnosticMonitor(read = {
            if (reads.incrementAndGet() == 2) second.countDown()
            mapOf("speed_status" to "missing_service", "reverse_status" to "permission_denied")
        }, emit = { output.add(it) }, clock = {
            time.get().also { if (it == 219L) beforeDeadline.countDown() }
        }, periodMs = 10, failureBackoffMs = 120).use { monitor ->
            monitor.setActive(true)
            output.sample()
            time.set(219)
            assertTrue(beforeDeadline.await(2, TimeUnit.SECONDS))
            assertEquals(1, reads.get())
            time.set(220)
            assertTrue(second.await(2, TimeUnit.SECONDS))
        }
    }

    @Test fun stableValuesAreSummarizedAndChangesAreLoggedWithoutWaitingForHeartbeat() {
        val time = AtomicLong(100)
        val raw = AtomicInteger(10); val output = LinkedBlockingQueue<String>()
        val threeReads = CountDownLatch(3)
        VehicleDiagnosticMonitor(read = { threeReads.countDown(); valid(raw.get()) }, emit = { output.add(it) },
            clock = { time.get() }, periodMs = 10, heartbeatMs = 50).use { monitor ->
            monitor.setActive(true)
            assertTrue(output.sample().contains("speed_raw=10"))
            assertTrue(threeReads.await(2, TimeUnit.SECONDS))
            assertFalse(output.any { it.startsWith("vehicle_probe ") })
            time.set(150)
            assertTrue(output.sample().contains("speed_raw=10"))
            raw.set(11)
            assertTrue(output.sample().contains("speed_raw=11"))
            monitor.setActive(false)
        }
    }

    @Test fun boundedManualCaptureExpiresWithoutWaitingForTheUiThread() {
        val wanted = AtomicBoolean(true); val calls = AtomicInteger()
        val output = LinkedBlockingQueue<String>()
        VehicleDiagnosticMonitor(read = { calls.incrementAndGet(); valid(0) }, emit = { output.add(it) },
            shouldContinue = { wanted.get() }, periodMs = 10).use { monitor ->
            monitor.setActive(true); output.sample(); wanted.set(false)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var stopped = false
            while (System.nanoTime() < deadline) {
                if (output.poll(100, TimeUnit.MILLISECONDS)?.contains("vehicle_capture active=false") == true) { stopped = true; break }
            }
            assertTrue(stopped)
            val before = calls.get()
            monitor.setActive(true)
            assertTrue(generateSequence { output.poll(1, TimeUnit.SECONDS) }.take(3).any { it.contains("vehicle_capture active=false") })
            assertEquals(before, calls.get())
        }
    }
}
