package io.github.gcbond.openhc.diagnostics

import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.util.Properties
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 单写入线程的有界飞行记录器。生产线程不做文件或系统命令 I/O。 */
internal class FlightRecorder(
    private val root: File,
    private val metadata: Map<String, String>,
    private val wall: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 },
    private val limits: Limits = Limits(),
    private val collect: (File) -> Unit = {},
    private val openIncident: (File) -> java.io.InputStream = { it.inputStream() },
    private val automaticCaptureEnabled: () -> Boolean = { true },
) : Closeable {
    data class Limits(
        val segmentBytes: Int = 512 * 1024,
        val segments: Int = 4,
        val sessions: Int = 8,
        val archiveBytes: Long = 16 * 1024 * 1024,
        val commandQueue: Int = 512,
        val incidentCooldownMs: Long = 90_000,
        val postWindowMs: Long = 5_000,
    )
    private class Command(val critical: Boolean, private val body: () -> Unit) : Runnable { override fun run() = body() }
    private val dropped = AtomicLong()
    private val errors = AtomicLong()
    private val queue = ArrayBlockingQueue<Runnable>(limits.commandQueue)
    private val writer = object : ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, queue, { r -> Thread(r, "OpenHC-DiagnosticWriter").apply { isDaemon = true } }) {
        override fun terminated() {
            try { out?.close() } catch (_: Exception) { errors.incrementAndGet() } finally { out = null }
        }
    }
    private val captures = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "OpenHC-DiagnosticCapture").apply { isDaemon = true } }
    private val timer = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "OpenHC-DiagnosticTimer").apply { isDaemon = true } }
    private val pending = ConcurrentLinkedQueue<CountDownLatch>()
    private val submitLock = Any()
    private val activeIncidentFolders = HashSet<File>()
    private val protected = HashMap<File, Int>() // 仅写入线程访问。
    @Volatile private var closed = false
    @Volatile var currentFile: File? = null
        private set
    private var current: File? = null
    private var out: BufferedWriter? = null
    private var bytes = 0
    private var lastFlush = 0L
    private var lastIncident: Long? = null
    private var activeProjected = false
    private var mediaRequested = false
    private var lastAudioAt: Long? = null
    private var idleCaptured = false
    private var segment = 0

    init {
        require(limits.segmentBytes >= 128 && limits.segments > 0 && limits.sessions >= 3 && limits.commandQueue >= 8)
        submit(true) {
            root.mkdirs()
            root.listFiles()?.filter { it.name.startsWith(".export-") }?.forEach { remove(it) }
            newSession("startup", emptyMap())
        }
        timer.scheduleWithFixedDelay({ checkProgress() }, 1, 1, TimeUnit.SECONDS)
    }

    // Same writer ordering as session start/end, without writing a log line for every heartbeat.
    fun audioProgress() {
        val uptime = elapsed()
        submit(false) { lastAudioAt = uptime; idleCaptured = false }
    }

    internal fun checkProgress() = submit(false) {
        out?.flush()
        val audioAt = lastAudioAt
        if (automaticCaptureEnabled() && activeProjected && mediaRequested && audioAt != null && !idleCaptured && elapsed() - audioAt >= 15_000) {
            idleCaptured = true
            incidentOnWriter("audio_progress_unknown")
        }
    }

    private fun submit(critical: Boolean, body: () -> Unit): Boolean = synchronized(submitLock) {
        if (closed) return false
        val task = Command(critical) { try { body() } catch (_: Exception) { errors.incrementAndGet() } }
        try { writer.execute(task); true }
        catch (_: java.util.concurrent.RejectedExecutionException) {
            if (critical) {
                val victim = queue.firstOrNull { it is Command && !it.critical }
                if (victim != null && queue.remove(victim)) {
                    dropped.incrementAndGet()
                    try { writer.execute(task); return true } catch (_: java.util.concurrent.RejectedExecutionException) { }
                }
            }
            dropped.incrementAndGet(); false
        }
    }

    private fun <T> call(timeoutMs: Long = 5_000, body: () -> T): T {
        val task = FutureTask(Callable(body))
        check(submit(true) { task.run() }) { "诊断写入队列繁忙或已关闭" }
        return task.get(timeoutMs, TimeUnit.MILLISECONDS)
    }

    fun record(tag: String, message: String, critical: Boolean = false) {
        val time = wall(); val uptime = elapsed()
        val safeTag = tag.take(80)
        val text = if (message.length <= 8192) message else message.take(4096) + "\n<truncated>\n" + message.takeLast(4096)
        submit(critical || text.contains("incident:") || safeTag.contains("Crash")) {
            append(safeTag, text, time, uptime)
            if (text.contains("手机音频焦点")) {
                if (text.contains("要焦点")) mediaRequested = true
                else if (text.contains("放弃焦点")) mediaRequested = false
            }
            val signal = Regex("incident:([a-zA-Z0-9_]{1,64})").find(text)?.groupValues?.get(1)
            when {
                signal != null -> incidentOnWriter(signal)
                text.contains("积压超限丢掉旧数据") -> incidentOnWriter("audio_queue_overflow")
                text.contains("送帧队列积压超限") -> incidentOnWriter("video_backlog")
                text.contains("送帧时出现意外异常") -> incidentOnWriter("video_decoder_error")
                text.contains("播放失败，之后不再出声") -> incidentOnWriter("audio_player_failed")
                text.contains("协议线程意外结束") || text.contains("视频解包线程没有按时退出") -> incidentOnWriter("media_worker_failed")
            }
        }
    }

    fun beginSession(label: String, attributes: Map<String, String>) = submit(true) { newSession(label, attributes) }
    fun projecting() = submit(true) {
        activeProjected = true
        current?.let { File(it, "projecting.marker").writeText(elapsed().toString()) }
    }
    fun endSession(reason: String, abnormal: Boolean) = submit(true) {
        append("session", "ended:$reason", wall(), elapsed())
        activeProjected = false; mediaRequested = false
        current?.let { File(it, "ended.properties").writeText("elapsedMs=${elapsed()}\nreason=${DiagnosticText.redact(reason).replace('\n', ' ')}\nabnormal=$abnormal\n") }
        if (abnormal) incidentOnWriter("connection_ended")
        out?.flush()
    }
    fun incident(reason: String) = submit(true) {
        append("incident", reason, wall(), elapsed())
        incidentOnWriter(reason.replace(Regex("[^a-zA-Z0-9_]"), "_").take(64))
    }

    private fun newSession(label: String, attributes: Map<String, String>) {
        out?.close(); out = null
        val sequenceFile = File(root, "sequence.txt")
        val saved = sequenceFile.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull() ?: 0
        val existing = root.listFiles()?.mapNotNull { it.name.takeIf { n -> n.matches(Regex("s[0-9]+")) }?.drop(1)?.toLongOrNull() }?.maxOrNull() ?: 0
        val n = maxOf(saved, existing) + 1 // 异常掉电损坏计数文件时，绝不覆盖已有投屏现场。
        sequenceFile.writeText(n.toString())
        val dir = File(root, "s%012d".format(n)); check(dir.mkdirs() || dir.isDirectory)
        current = dir; segment = 0; bytes = 0
        activeProjected = false; mediaRequested = false; lastAudioAt = null; idleCaptured = false
        val properties = Properties()
        for ((key, value) in metadata + attributes) if (key in SAFE_METADATA) properties.setProperty(key, value.take(512))
        properties.setProperty("label", DiagnosticText.redact(label).take(100))
        properties.setProperty("wallMs", wall().toString()); properties.setProperty("elapsedMs", elapsed().toString())
        File(dir, "manifest.properties").outputStream().use { properties.store(it, "OpenHC diagnostic session") }
        openSegment()
        append("session", "begin:$label", wall(), elapsed())
        prune()
    }

    private fun openSegment() {
        val dir = checkNotNull(current)
        currentFile = File(dir, "events-%06d.ndjson".format(segment))
        out = checkNotNull(currentFile).bufferedWriter(Charsets.UTF_8)
        bytes = 0
    }

    private fun append(tag: String, message: String, time: Long, uptime: Long) {
        if (current == null) return
        val safe = DiagnosticText.redact(message)
        val fields = DiagnosticText.fields(safe)
        val values = fields.entries.joinToString(",") { DiagnosticText.json(it.key) + ":" + it.value }
        val line = "{\"wallMs\":$time,\"elapsedMs\":$uptime,\"session\":${DiagnosticText.json(current!!.name)}," +
            "\"tag\":${DiagnosticText.json(tag)},\"kind\":\"${if (fields.isEmpty()) "event" else "metric"}\"," +
            "\"message\":${DiagnosticText.json(safe)},\"fields\":{$values}}\n"
        val length = line.toByteArray(Charsets.UTF_8).size
        if (bytes > 0 && bytes + length > limits.segmentBytes) {
            out?.close(); segment++; openSegment()
            current!!.listFiles()?.filter { it.name.startsWith("events-") }?.sortedBy { it.name }?.dropLast(limits.segments)?.forEach { it.delete() }
            prune()
        }
        out?.append(line); bytes += length
        if (uptime - lastFlush >= 500) { out?.flush(); lastFlush = uptime }
    }

    private fun incidentOnWriter(reason: String) {
        if (!automaticCaptureEnabled()) return
        val dir = current ?: return
        val now = elapsed()
        if (lastIncident?.let { now - it < limits.incidentCooldownMs } == true) return
        val incidents = dir.listFiles()?.filter { it.isDirectory && it.name.startsWith("incident-") }?.sortedBy { it.name } ?: emptyList()
        if (incidents.size >= 2) {
            val oldest = incidents.firstOrNull { File(it, "capture.complete").exists() || it !in activeIncidentFolders } ?: return
            remove(oldest) // 固定保留最新两次完整现场，长途行车中的后续故障也能封存。
        }
        lastIncident = now
        out?.flush()
        val folder = File(dir, "incident-$now"); if (!folder.mkdirs()) return
        File(folder, "trigger.properties").writeText("reason=$reason\nelapsedMs=$now\nwallMs=${wall()}\n")
        File(folder, "before.ndjson").writeText(tail(dir, 256 * 1024))
        activeIncidentFolders.add(folder)
        protected[dir] = (protected[dir] ?: 0) + 1
        val latch = CountDownLatch(1); pending.add(latch)
        captures.execute {
            try { collect(folder) }
            catch (e: Exception) { File(folder, "capture-error.txt").writeText(DiagnosticText.redact("${e.javaClass.simpleName}: ${e.message}")) }
            finally {
                if (closed) { pending.remove(latch); latch.countDown() }
                else try { timer.schedule({
                    if (!submit(true) {
                        try {
                            val remaining = (protected[dir] ?: 1) - 1
                            if (remaining <= 0) protected.remove(dir) else protected[dir] = remaining
                            if (File(dir, "cleared.marker").exists()) { if (remaining <= 0) remove(dir) }
                            else {
                                out?.flush()
                                File(folder, "after.ndjson").writeText(tail(dir, 256 * 1024))
                                File(folder, "capture.complete").writeText("elapsedMs=${elapsed()}\n")
                            }
                            prune()
                        } finally { activeIncidentFolders.remove(folder); pending.remove(latch); latch.countDown() }
                    }) { pending.remove(latch); latch.countDown() }
                }, limits.postWindowMs, TimeUnit.MILLISECONDS) }
                catch (_: java.util.concurrent.RejectedExecutionException) { pending.remove(latch); latch.countDown() }
            }
        }
    }

    private fun sessions(): List<File> = root.listFiles()?.filter { it.isDirectory && it.name.matches(Regex("s[0-9]+")) && !File(it, "cleared.marker").exists() }?.sortedBy { it.name } ?: emptyList()
    private fun selected(): List<File> {
        val all = sessions()
        val projected = all.lastOrNull { File(it, "projecting.marker").exists() }
        val incident = all.lastOrNull { dir -> dir.listFiles()?.any { it.name.startsWith("incident-") } == true }
        return listOfNotNull(projected, incident, current).distinct().filter { it.exists() && !File(it, "cleared.marker").exists() }
    }
    private fun prune() {
        val all = sessions().toMutableList()
        val keep = selected().toSet() + protected.keys
        var totalBytes = all.sumOf { size(it) }
        for (dir in all.toList()) {
            if (all.size <= limits.sessions && totalBytes <= limits.archiveBytes) break
            if (dir in keep) continue
            totalBytes -= size(dir); remove(dir); all.remove(dir)
        }
    }
    private fun size(file: File): Long = if (!file.isDirectory) file.length() else file.listFiles()?.sumOf { size(it) } ?: 0
    private fun remove(file: File) {
        if (!file.absolutePath.startsWith(root.absolutePath + File.separator)) return
        if (!file.canonicalPath.startsWith(root.canonicalPath + File.separator)) { file.delete(); return }
        if (file.isDirectory) file.listFiles()?.forEach { remove(it) }
        file.delete()
    }
    private fun tail(dir: File, maxBytes: Int): String {
        val files = dir.listFiles()?.filter { it.name.startsWith("events-") }?.sortedByDescending { it.name } ?: emptyList()
        val chunks = ArrayList<String>(); var left = maxBytes
        for (file in files) {
            if (left <= 0) break
            val data = file.readBytes(); val start = (data.size - left).coerceAtLeast(0)
            var newline = -1
            if (start > 0) for (i in start until data.size) if (data[i] == '\n'.code.toByte()) { newline = i; break }
            val from = if (newline >= 0) newline + 1 else start
            chunks.add(String(data, from, data.size - from, Charsets.UTF_8)); left -= data.size - from
        }
        return chunks.asReversed().joinToString("")
    }

    fun text(): String = call { out?.flush(); selected().joinToString("\n") { tail(it, 512 * 1024) } }
    fun flush(): Boolean = try { call(500) { out?.flush(); true } } catch (_: Exception) { false }
    fun clear() = call {
        out?.close(); out = null
        for (dir in sessions()) if (dir in protected) File(dir, "cleared.marker").writeText("true") else remove(dir)
        newSession("cleared", emptyMap())
    }

    /** 调用方须在后台执行；先复制一个一致快照，压缩／U盘慢写不占日志写入线程。 */
    fun exportZip(destination: File): File {
        call { out?.flush() } // 建立屏障，先处理此前已入队的故障，再等待其快照。
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18)
        for (latch in pending.toList()) {
            val left = deadline - System.nanoTime()
            if (left > 0) latch.await(left, TimeUnit.NANOSECONDS)
        }
        val snapshot = call {
            out?.flush()
            val dir = File(root, ".export-${wall()}-${System.nanoTime()}"); check(dir.mkdirs())
            val properties = Properties()
            properties.setProperty("format", "openhc-diagnostics-1")
            properties.setProperty("droppedEvents", dropped.get().toString())
            properties.setProperty("writerErrors", errors.get().toString())
            properties.setProperty("pendingCaptures", pending.size.toString())
            val chosen = selected()
            properties.setProperty("selectedSessions", chosen.joinToString(",") { it.name })
            val skipped = mutableListOf<String>()
            for (session in chosen) {
                val target = File(dir, session.name); target.mkdirs()
                for (file in session.listFiles().orEmpty()) {
                    if (file.isFile && file.canonicalFile.parentFile == session.canonicalFile && (file.name.matches(Regex("events-[0-9]+\\.ndjson")) || file.name in SESSION_FILES)) file.copyTo(File(target, file.name))
                    if (file.isDirectory && file.canonicalFile.parentFile == session.canonicalFile && file.name.startsWith("incident-")) {
                        val child = File(target, file.name); child.mkdirs()
                        val complete = File(file, "capture.complete").exists()
                        for (part in file.listFiles().orEmpty()) if (part.isFile && part.canonicalFile.parentFile == file.canonicalFile &&
                            (part.name in INCIDENT_FILES || (complete && part.name.matches(Regex("(?:root|app)-[a-z0-9_-]+\\.(?:txt|properties)"))))) {
                            // 旧版 su 可能以 0600 创建快照。只容忍源文件打开失败，写入失败仍需上报。
                            val input = try { openIncident(part) } catch (_: java.io.FileNotFoundException) {
                                skipped.add(part.relativeTo(root).invariantSeparatorsPath)
                                continue
                            }
                            input.use { source -> File(child, part.name).outputStream().use { source.copyTo(it) } }
                        }
                    }
                }
            }
            properties.setProperty("skippedIncidentFiles", skipped.joinToString(","))
            File(dir, "bundle.properties").outputStream().use { properties.store(it, "OpenHC diagnostic bundle") }
            dir
        }
        val partial = File(destination.parentFile, destination.name + ".part")
        try {
            destination.parentFile?.mkdirs()
            FileOutputStream(partial).use { output ->
                val zip = ZipOutputStream(output)
                for (file in snapshot.walkTopDown().filter { it.isFile }) {
                    zip.putNextEntry(ZipEntry(file.relativeTo(snapshot).invariantSeparatorsPath))
                    val raw = file.readText(Charsets.UTF_8)
                    val safe = if (file.name.endsWith("properties") && file.name in SESSION_FILES + "bundle.properties") raw else DiagnosticText.redact(raw)
                    zip.write(safe.toByteArray(Charsets.UTF_8)); zip.closeEntry()
                }
                zip.finish(); zip.flush(); output.fd.sync(); zip.close()
            }
            check(!destination.exists() && partial.renameTo(destination)) { "不能完成诊断包写入" }
            check(destination.length() > 0) { "诊断包为空" }
            return destination
        } finally { partial.delete(); remove(snapshot) }
    }

    override fun close() {
        if (closed) return
        synchronized(submitLock) {
            if (closed) return
            // terminated() 在已排空任务之后关闭writer，队列全为critical时也不丢关闭操作。
            closed = true
            writer.shutdown(); captures.shutdownNow(); timer.shutdownNow()
        }
        writer.awaitTermination(5, TimeUnit.SECONDS)
    }

    companion object {
        private val SAFE_METADATA = setOf("appVersion", "versionCode", "buildId", "sdk", "manufacturer", "model", "display", "route", "resolution", "fps", "audioMode", "audioTransport", "audioCodec", "multiBus")
        private val SESSION_FILES = setOf("manifest.properties", "ended.properties", "projecting.marker")
        private val INCIDENT_FILES = setOf("trigger.properties", "before.ndjson", "after.ndjson", "capture.complete", "capture-error.txt")
    }
}
