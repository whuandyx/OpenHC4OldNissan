package io.github.gcbond.openhc.diagnostics
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.test.*
class FlightRecorderTest {
    @Test fun silentHeartbeatPreservesIdleDetectionWithoutLogTraffic() {
        val root = directory()
        val now = java.util.concurrent.atomic.AtomicLong(1)
        val captured = CountDownLatch(1)
        FlightRecorder(root, emptyMap(), elapsed = now::get, collect = { captured.countDown() }).use { r ->
            r.beginSession("projected", emptyMap())
            r.projecting()
            r.record("OpenHC-Audio", "手机音频焦点 要焦点")
            val before = r.text()
            repeat(5) {
                now.addAndGet(5000)
                r.audioProgress()
                r.checkProgress()
                assertEquals(before, r.text())
            }
            assertEquals(1L, captured.count)
            now.addAndGet(15001)
            r.checkProgress()
            assertTrue(captured.await(3, TimeUnit.SECONDS))
        }
        root.deleteRecursively()
    }

    private fun directory() = Files.createTempDirectory("openhc-flight-test-").toFile()
    private fun contents(zip: File): Map<String, String> = ZipFile(zip).use { z -> z.entries().asSequence().associate { it.name to z.getInputStream(it).bufferedReader().use { r -> r.readText() } } }
    @Test fun unreadableLegacyRootSnapshotDoesNotBlockExport() {
        val root = directory()
        FlightRecorder(root, emptyMap(), openIncident = {
            if (it.name == "root-usb.properties") throw java.io.FileNotFoundException("EACCES")
            it.inputStream()
        }).use { r ->
            r.beginSession("waiting", emptyMap())
            r.record("wifi", "startup"); r.flush()
            val folder = File(r.currentFile!!.parentFile, "incident-123").apply { mkdirs() }
            for (name in listOf("capture.complete", "root-usb.properties", "app-test.txt")) File(folder, name).writeText("test")
            val files = contents(r.exportZip(File(root, "bundle.zip")))
            assertTrue(files.getValue("bundle.properties").contains("incident-123/root-usb.properties"))
            assertFalse(files.keys.any { it.endsWith("root-usb.properties") })
            assertTrue(files.keys.any { it.endsWith("app-test.txt") })
            assertTrue(files.values.any { it.contains("startup") })
        }
    }
    @Test fun projectionSurvivesWaitingAndRestartWithoutSecrets() {
        val root = directory()
        FlightRecorder(root, mapOf("appVersion" to "test", "privateKey" to "never")).use { r ->
            r.beginSession("projected", emptyMap()); r.projecting()
            r.record("audio", "authKey=secretvalue 00:11:22:33:44:55 keyCode=88"); r.flush()
            File(r.currentFile!!.parentFile, "events-private.bin").writeText("never-export-this")
        }
        File(root, "sequence.txt").writeText("") // 模拟掉电截断计数文件。
        FlightRecorder(root, emptyMap()).use { r ->
            repeat(12) { r.beginSession("waiting", emptyMap()) }; r.flush()
            val files = contents(r.exportZip(File(root, "bundle.zip"))); val text = files.values.joinToString()
            assertTrue(text.contains("keyCode=88")); assertFalse(text.contains("secretvalue"))
            assertFalse(text.contains("00:11:22:33:44:55")); assertFalse(text.contains("never")); assertFalse(files.keys.any { it.endsWith("events-private.bin") })
            assertTrue(files.keys.any { it.endsWith("projecting.marker") })
            assertTrue(root.listFiles()!!.count { it.name.matches(Regex("s[0-9]+")) } <= 8)
        }
    }
    @Test fun faultRateLimitAndNonblockingCollection() {
        val root = directory(); val entered = CountDownLatch(1); val release = CountDownLatch(1)
        FlightRecorder(root, emptyMap(), limits = FlightRecorder.Limits(postWindowMs = 0), collect = { folder ->
            entered.countDown(); release.await(2, TimeUnit.SECONDS)
            File(folder, "app-test.txt").writeText("pin=123456"); File(folder, "identity.bin").writeText("private material")
        }).use { r ->
            r.beginSession("projected", emptyMap()); r.projecting(); r.incident("manual")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            repeat(100) { r.record("audio", "queueMs=$it") }; assertTrue(r.flush())
            r.incident("duplicate"); release.countDown()
            val files = contents(r.exportZip(File(root, "bundle.zip")))
            assertEquals(1, files.keys.count { it.endsWith("trigger.properties") })
            assertTrue(files.keys.any { it.endsWith("capture.complete") }); assertTrue(files.keys.any { it.endsWith("app-test.txt") })
            assertFalse(files.keys.any { it.contains("identity") }); assertFalse(files.values.joinToString().contains("123456"))
        }
    }
    @Test fun segmentRetentionAndAtomicExport() {
        val root = directory()
        FlightRecorder(root, emptyMap(), limits = FlightRecorder.Limits(segmentBytes = 1024, segments = 2)).use { r ->
            repeat(40) { r.record("test", "$it " + "message ".repeat(20)) }; r.flush()
            val zip = r.exportZip(File(root, "bundle.zip")); val before = zip.readBytes()
            assertEquals(2, contents(zip).keys.count { it.endsWith("ndjson") })
            assertFails { r.exportZip(zip) }; assertContentEquals(before, zip.readBytes()); assertFalse(File(root, "bundle.zip.part").exists())
        }
    }
    @Test fun clearDuringCaptureDoesNotResurrectOldSession() {
        val root = directory(); val started = CountDownLatch(1); val release = CountDownLatch(1)
        FlightRecorder(root, emptyMap(), limits = FlightRecorder.Limits(postWindowMs = 0), collect = { started.countDown(); release.await(2, TimeUnit.SECONDS) }).use { r ->
            r.record("test", "old-session-content"); r.incident("manual")
            assertTrue(started.await(2, TimeUnit.SECONDS)); r.clear(); release.countDown()
            assertFalse(contents(r.exportZip(File(root, "bundle.zip"))).values.joinToString().contains("old-session-content"))
        }
    }
    @Test fun redactionAndNumericFields() {
        assertEquals("\"a\\n\\\"b\"", DiagnosticText.json("a\n\"b"))
        assertEquals("7", DiagnosticText.fields("queueMs=007")["queueMs"])
        assertEquals("keyCode=88", DiagnosticText.redact("keyCode=88"))
        assertFalse(DiagnosticText.redact("password:secretvalue").contains("secretvalue"))
    }
    @Test fun disabledAutomaticCaptureDoesNotRunSystemCommands() {
        val root = directory(); val calls = java.util.concurrent.atomic.AtomicInteger()
        FlightRecorder(root, emptyMap(), collect = { calls.incrementAndGet() }, automaticCaptureEnabled = { false }).use { r ->
            r.incident("manual"); r.record("test", "incident:audio_fatal"); r.flush()
            val files = contents(r.exportZip(File(root, "bundle.zip")))
            assertEquals(0, calls.get()); assertFalse(files.keys.any { it.endsWith("trigger.properties") })
        }
    }

    @Test fun longDriveKeepsTheMostRecentFaults() {
        val root = directory(); val time = java.util.concurrent.atomic.AtomicLong(1000)
        FlightRecorder(root, emptyMap(), elapsed = { time.get() }, limits = FlightRecorder.Limits(postWindowMs = 0)).use { r ->
            repeat(3) { index ->
                r.incident("fault_$index")
                r.exportZip(File(root, "bundle$index.zip"))
                time.addAndGet(100_000)
            }
            val files = contents(r.exportZip(File(root, "latest.zip")))
            val triggers = files.filterKeys { it.endsWith("trigger.properties") }.values.joinToString()
            assertEquals(2, files.keys.count { it.endsWith("trigger.properties") })
            assertFalse(triggers.contains("fault_0")); assertTrue(triggers.contains("fault_2"))
        }
    }

    @Test fun saturatedWriterDropsOrdinaryEventsButRetainsCrash() {
        val root = directory(); val block = java.util.concurrent.atomic.AtomicBoolean()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        FlightRecorder(root, emptyMap(), elapsed = {
            if (Thread.currentThread().name == "OpenHC-DiagnosticWriter" && block.compareAndSet(true, false)) {
                entered.countDown(); release.await(2, TimeUnit.SECONDS)
            }
            System.nanoTime() / 1_000_000
        }, limits = FlightRecorder.Limits(commandQueue = 8)).use { r ->
            assertTrue(r.flush()); block.set(true); r.beginSession("slow-io", emptyMap())
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            repeat(100) { r.record("ordinary", "event=$it") }
            r.record("OpenHC-Crash", "critical-crash-evidence", critical = true)
            release.countDown()
            val files = contents(r.exportZip(File(root, "bundle.zip")))
            assertTrue(files.values.joinToString().contains("critical-crash-evidence"))
            val props = java.util.Properties().apply { load(files.getValue("bundle.properties").reader()) }
            assertTrue(props.getProperty("droppedEvents").toLong() > 0)
        }
    }

    @Test fun shutdownFlushesEvenWhenCriticalQueueIsFull() {
        val root = directory(); val block = java.util.concurrent.atomic.AtomicBoolean()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val recorder = FlightRecorder(root, emptyMap(), elapsed = {
            if (Thread.currentThread().name == "OpenHC-DiagnosticWriter" && block.compareAndSet(true, false)) {
                entered.countDown(); release.await(2, TimeUnit.SECONDS)
            }
            System.nanoTime() / 1_000_000
        }, limits = FlightRecorder.Limits(commandQueue = 8))
        assertTrue(recorder.flush()); block.set(true); recorder.beginSession("slow-io", emptyMap())
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        repeat(8) { recorder.record("critical", "critical_$it", critical = true) }
        val closer = Thread { recorder.close() }.apply { isDaemon = true; start() }
        release.countDown(); closer.join(3000)
        assertFalse(closer.isAlive)
        assertTrue(recorder.currentFile!!.readText().contains("critical_7"))
    }

}
