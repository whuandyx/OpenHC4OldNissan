package io.github.gcbond.openhc.platform.media

import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import io.github.gcbond.openhc.platform.compat.DiagLog
import java.io.Closeable
import java.nio.ByteBuffer

/**
 * 播放手机投过来的一路声音：PCM 直接写 AudioTrack；AAC 先经 MediaCodec 解成 PCM 再写。
 *
 * - **线程**：[queuePcm] / [queueAac] 可以在任意线程调用（通常是协议线程），只复制数据、入队，不阻塞；
 *   解码和阻塞的 AudioTrack.write 都在本类自己的线程上做，[Listener] 也在那个线程上回调。
 * - **缓冲**（参数见 [AudioTuning]）：先攒够起播门槛再开始放；队列长期高于削峰目标就逐块丢最旧的，突发积压超过上限
 *   一次丢回目标；输出快放空（欠载，包括手机暂停播放）时暂停，重新攒够再放。策略在 [AudioJitterQueue]。
 * - **输出**：按 [usage] 设音轨的用途（媒体、导航、提示与语音、通话，见 [AudioUsage.attributes]），音量跟系统对应的那一档走；
 *   设置里给媒体、导航指定了声道号的按号建（[AudioTuning.streamFor]，建音轨见 [PcmTrack]）；
 *   安卓 8.0 起按 [AudioTuning.lowLatency] 向系统要低延迟的输出路径。本类不申请音频焦点（见 [AudioFocusController]），
 *   失去焦点时由调用方用 [setVolume] 压低或静音。
 * - **延迟**：播放线程每隔一会儿算一次 [latency]（队列、解码、音轨已写未播、硬件四段），日志用。
 * - 一个对象对应一次数据会话里的一路：会话结束就 [close]，之后不再出声，线程退出、AudioTrack 和解码器释放。
 */
class AudioPlayer(
    val format: Format,
    private val listener: Listener = Listener { },
    val tuning: AudioTuning = AudioTuning(),
    val usage: AudioUsage = AudioUsage.MEDIA,
) : Closeable {

    enum class Encoding { PCM_16, AAC }

    /** 输入的格式。PCM 是 16 位小端交错（大端的由 [queuePcm] 转换）；AAC 是逐帧的 AAC-LC（可以带 ADTS 头）。 */
    class Format(val sampleRate: Int, val channels: Int, val encoding: Encoding) {
        init {
            require(sampleRate in 8_000..192_000) { "采样率超出范围: $sampleRate" }
            require(channels in 1..2) { "只支持单声道和双声道: $channels" }
        }

        val frameBytes: Int get() = 2 * channels

        override fun toString() = "${sampleRate}Hz/${channels}声道/$encoding"
    }

    sealed class Event {
        /**
         * AudioTrack 建好了：系统最小缓冲、申请的和实际拿到的缓冲（帧数来自 `getBufferSizeInFrames`），
         * 安卓 7.0 起的缓冲容量、安卓 8.0 起实际拿到的性能模式（拿不到的为 null）。
         */
        class TrackReady(
            val sampleRate: Int,
            val frameBytes: Int,
            val minimumBytes: Int,
            val requestedBytes: Int,
            val bufferFrames: Int,
            val capacityFrames: Int?,
            val lowLatencyRequested: Boolean,
            val performanceMode: Int?,
            /** 这一路实际走了哪条路（指定的声道号、导航那一路的属性，见 [PcmTrack.Built.route]），普通情况为空。 */
            val attributesNote: String = "",
        ) : Event() {
            private fun millis(frames: Long) = AudioTuning.millisFor(sampleRate, frames)

            override fun toString(): String {
                val capacity = capacityFrames?.let { "，容量 $it 帧（${millis(it.toLong())}ms）" } ?: ""
                val mode = when (performanceMode) {
                    null -> "系统低于安卓 8.0，没有性能模式"
                    AudioTrack.PERFORMANCE_MODE_LOW_LATENCY -> "低延迟"
                    AudioTrack.PERFORMANCE_MODE_POWER_SAVING -> "省电"
                    AudioTrack.PERFORMANCE_MODE_NONE -> "普通"
                    else -> "未知（$performanceMode）"
                }
                return "音轨就绪：系统最小缓冲 $minimumBytes 字节（${millis(minimumBytes.toLong() / frameBytes)}ms），" +
                    "申请 $requestedBytes 字节（${millis(requestedBytes.toLong() / frameBytes)}ms），" +
                    "实际 $bufferFrames 帧 = ${bufferFrames.toLong() * frameBytes} 字节（${millis(bufferFrames.toLong())}ms）$capacity；" +
                    "性能模式 $mode（${if (lowLatencyRequested) "申请了低延迟" else "没申请低延迟"}）" +
                    (if (attributesNote.isNotEmpty()) "；音轨属性 $attributesNote" else "")
            }
        }


        /** 第一次开始出声：起播时攒了多少毫秒。 */
        class Started(val bufferedMillis: Long) : Event() {
            override fun toString() = "开始出声（起播缓冲 ${bufferedMillis}ms）"
        }

        /** 输出放空，暂停并重新攒数据（手机暂停播放或数据断流）。[count] 是累计次数。 */
        class Starved(val count: Int) : Event() {
            override fun toString() = "缓冲放空，暂停并重新攒数据（累计 $count 次）"
        }

        /** 放空之后重新攒够、又开始出声。 */
        class Resumed(val bufferedMillis: Long) : Event() {
            override fun toString() = "重新开始出声（起播缓冲 ${bufferedMillis}ms）"
        }

        /** 积压超限丢了数据；[totalFrames] 是累计丢掉的帧数。 */
        class Dropped(val totalFrames: Long, val totalMillis: Long) : Event() {
            override fun toString() = "积压超限丢掉旧数据（累计 $totalFrames 帧，约 ${totalMillis}ms）"
        }

        /** 解码器报告的输出格式。 */
        class OutputFormat(val sampleRate: Int, val channels: Int) : Event() {
            override fun toString() = "解码输出 ${sampleRate}Hz/$channels 声道"
        }

        /** 出错：AudioTrack 或解码器建不起来、写失败等。[fatal] 为 true 时之后不再出声。 */
        class Failed(val detail: String, val fatal: Boolean) : Event() {
            override fun toString() = (if (fatal) "播放失败，之后不再出声：" else "播放出错：") + detail
        }
    }

    fun interface Listener {
        fun onAudioPlayerEvent(event: Event)
    }

    private val timing = if (tuning.cushionMillis > 0) AudioTimingWindow() else null

    fun recordArrival(nowMillis: Long) {
        timing?.arrival(nowMillis)
    }

    fun takeTimingReport(): String = timing?.report() ?: ""

    private val pcmPool = if (format.encoding == Encoding.PCM_16) PcmBufferPool() else null
    private val queue = AudioJitterQueue(
        startFrames = tuning.startFrames(format.sampleRate),
        targetFrames = tuning.targetFrames(format.sampleRate),
        maxFrames = tuning.maxFrames(format.sampleRate),
        trimHoldMillis = tuning.trimHoldMillis.toLong(),
        trimSpacingMillis = tuning.trimSpacingMillis.toLong(),
        trimStepFrames = tuning.trimStepFrames(format.sampleRate),
        startWindowMillis = tuning.startWindowMillis.toLong(),
    )

    @Volatile
    private var closed = false

    private val thread = Thread({ run() }, "OpenHC-AudioPlayer-${usage.name.lowercase()}")

    /** 调用方要的音量（0～1），播放线程发现变了就设到音轨上。 */
    @Volatile
    private var requestedVolume = 1f

    // ---------------- 以下只在播放线程上访问 ----------------
    private var track: AudioTrack? = null
    private var trackRate = 0
    private var trackChannels = 0
    private var trackFrameBytes = 4
    private val headWatch = PlaybackHeadWatch()
    private var framesWritten = 0L
    private var playing = false
    private var smoother: PcmTransitionSmoother? = null
    private var continuity: PcmContinuity? = null
    private var silenceBuffer = ByteArray(0)
    private var concealedFrames = 0L
    private var started = false
    @Volatile
    private var dead = false
    @Volatile
    private var released = false
    private var decoder: MediaCodec? = null
    private var decoderErrors = 0

    /** 已经打印过几条 AAC 帧诊断（只打前几条，免得刷屏）。 */
    private var decoderDiagnostics = 0
    private var presentationUs = 0L
    private var pcm = ByteArray(PCM_SCRATCH)
    private val info = MediaCodec.BufferInfo()
    private var reportedDropped = 0L
    private var dropReportAt = 0L
    private var appliedVolume = 1f
    private var latencyAt = 0L
    private val inputFrameCounter = java.util.concurrent.atomic.AtomicLong()
    @Volatile
    private var lastInputAtMillis = 0L
    @Volatile
    private var writtenFramesSnapshot = 0L
    @Volatile
    private var playedFramesSnapshot = 0L
    @Volatile
    private var lastWriteAtMillis = 0L
    @Volatile
    private var lastPlayedAtMillis = 0L
    @Volatile
    private var errorSnapshot: String? = null
    @Volatile
    private var pcmPeakSnapshot: Int? = null
    @Volatile
    private var clippedSamplesSnapshot = 0L
    private val inputClock = AudioRateWindow()
    private val outputClock = AudioRateWindow(unsignedHead = true, minimumMillis = 250)
    @Volatile private var clockSnapshot: ClockSnapshot? = null
    val clockDiagnostic: String get() = clockSnapshot?.describeClock() ?: "音频时钟尚未采样"

    private class ClockSnapshot(
        val clockMillis: Long, val received: AudioRateWindow.Sample?, val consumed: AudioRateWindow.Sample?,
        val trackRate: Int, val requestedVolume: Float, val playing: Boolean, val concealedMillis: Long,
    ) {
        fun describeClock(): String {
            fun describe(sample: AudioRateWindow.Sample?): String = sample?.let {
                "${it.framesPerSecond}帧/s（窗口${it.millis}ms，距今${clockMillis - it.atMillis}ms）"
            } ?: "未知"
            return "接收${describe(received)}，音轨消费${describe(consumed)}，目标${trackRate}Hz，" +
                "音量$requestedVolume，播放中=$playing，短断供补静音${concealedMillis}ms"
        }
    }

    /** 送进解码器、解出来的帧数：差值就是还在解码器里的。 */
    private var decoderInFrames = 0L
    private var decoderOutFrames = 0L

    /** 最近一次算出的延迟拆分（播放线程约每 250ms 更新一次）；还没开始放时为 null。 */
    @Volatile
    var latency: AudioLatency? = null
        private set

    /** AudioTrack 自己统计的欠载次数（安卓 7.0 起才有，之前为 null）。 */
    @Volatile
    var trackUnderruns: Int? = null
        private set

    init {
        thread.isDaemon = true
        thread.start()
    }

    /** 已经入队、还没写进 AudioTrack 的毫秒数（粗略，给日志用）。 */
    val queuedMillis: Long get() = queue.bufferedFrames * 1000 / format.sampleRate

    /** 已经入队、还没写进 AudioTrack 的帧数。 */
    val queuedFrames: Long get() = queue.bufferedFrames.toLong()

    /** 已复制并接受的输入帧数。 */
    val inputFrames: Long get() = inputFrameCounter.get()

    /** 距最近一次接受输入帧的时间；尚未收到输入时为 null。 */
    val inputAgeMillis: Long?
        get() {
            val at = lastInputAtMillis
            if (at <= 0L) return null
            return (SystemClock.elapsedRealtime() - at).coerceAtLeast(0L)
        }

    /** 已从队列写入 AudioTrack 的累计帧数。 */
    val writtenFrames: Long get() = writtenFramesSnapshot

    /** 播放线程最近观察到的 AudioTrack 播放头位置。 */
    val playedFrames: Long get() = playedFramesSnapshot

    /** 距最近一次成功写入或播放头前进的时间；尚未有输出进度时为 null。 */
    val progressAgeMillis: Long?
        get() {
            val at = maxOf(lastWriteAtMillis, lastPlayedAtMillis)
            return ageMillis(at)
        }

    /** 距最近一次 AudioTrack.write 写入正数帧；用于区分写入仍成功但播放头冻结。 */
    val writeAgeMillis: Long? get() = ageMillis(lastWriteAtMillis)

    /** 距最近一次观察到 AudioTrack 播放头前进；尚未前进时为 null。 */
    val playbackHeadAgeMillis: Long? get() = ageMillis(lastPlayedAtMillis)

    /** 最近一次本地播放器错误，供诊断快照使用。 */
    val lastError: String? get() = errorSnapshot

    /** 解码/输入 PCM（可选 smoother 前）的绝对值峰值；不是扬声器实际输出，没样本时为 null。 */
    val pcmPeak: Int? get() = pcmPeakSnapshot

    /** 解码/输入 PCM（可选 smoother 前）中达到满幅的样本数。 */
    val clippedSamples: Long get() = clippedSamplesSnapshot

    private fun ageMillis(at: Long): Long? {
        if (at <= 0L) return null
        return (SystemClock.elapsedRealtime() - at).coerceAtLeast(0L)
    }

    /** 已确认 fatal、播放线程不会再消费输入。只由 fatal 路径置 true。 */
    val isDead: Boolean get() = dead

    /** 播放线程的 native 资源已经在 owner thread 完成释放。 */
    val isReleased: Boolean get() = released

    /** 累计放空次数。 */
    val starvations: Int get() = queue.starvations

    /** 稳态削峰丢掉的块数和毫秒数（累计）。 */
    val trimmedChunks: Int get() = queue.trimmedChunks
    val trimmedMillis: Long get() = queue.trimmedFrames * 1000 / format.sampleRate

    /** 起播窗口里压回目标丢掉的毫秒数（累计）。 */
    val startTrimmedMillis: Long get() = queue.startTrimmedFrames * 1000 / format.sampleRate

    /** 突发积压超过上限时丢掉的毫秒数（累计）。 */
    val droppedMillis: Long get() = queue.droppedFrames * 1000 / format.sampleRate

    /** 放一段 PCM（[bigEndian] 为 true 时按大端的 16 位采样读）。复制后入队，不阻塞。尾部不足一帧的字节丢掉。 */
    fun queuePcm(data: ByteArray, offset: Int, length: Int, bigEndian: Boolean) {
        check(format.encoding == Encoding.PCM_16) { "这个播放器不是 PCM 的" }
        if (closed || dead) return
        val copy = PcmBytes.copyLittleEndian(data, offset, length, format.frameBytes, bigEndian, pcmPool)
        if (copy.isEmpty()) return
        inputFrameCounter.addAndGet((copy.size / format.frameBytes).toLong())
        lastInputAtMillis = SystemClock.elapsedRealtime()
        queue.offer(copy, copy.size / format.frameBytes)
    }

    /** 放一个 AAC 帧（一个 RTP 包的载荷，可以带 ADTS 头）。复制后入队，不阻塞。 */
    fun queueAac(data: ByteArray, offset: Int, length: Int) {
        check(format.encoding == Encoding.AAC) { "这个播放器不是 AAC 的" }
        if (closed || dead || length <= 0) return
        inputFrameCounter.addAndGet(AacConfig.SAMPLES_PER_FRAME.toLong())
        lastInputAtMillis = SystemClock.elapsedRealtime()
        queue.offer(data.copyOfRange(offset, offset + length), AacConfig.SAMPLES_PER_FRAME)
    }

    /**
     * 这一路的音量（0 静音、1 原样），用来在失去音频焦点时压低或静音。任意线程调用，不阻塞；
     * 播放线程在下一块数据前设到音轨上（音轨重建后也沿用）。
     */
    fun setVolume(volume: Float) {
        requestedVolume = volume.coerceIn(0f, 1f)
    }

    /**
     * 停止：丢掉还没写进 AudioTrack 的数据，播放线程随即停下、释放 AudioTrack 和解码器。不阻塞（可以在协议线程上调），
     * 可以重复调用。要等资源真正释放完用 [awaitReleased]。
     */
    override fun close() {
        if (closed) return
        closed = true
        queue.close()
    }

    /** 等播放线程退出（资源已释放），最多 [timeoutMillis]。返回是否已经退出。 */
    fun awaitReleased(timeoutMillis: Long): Boolean {
        if (Thread.currentThread() === thread) return false
        try {
            thread.join(timeoutMillis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return !thread.isAlive
    }

    // ---------------- 播放线程 ----------------

    private fun run() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (e: RuntimeException) {
            // 拿不到高优先级也照样放。
        }
        try {
            // close() may run before this daemon gets its first CPU slice. Do not create an
            // AudioTrack for an object whose owner has already requested shutdown; the finally
            // release remains on this playback thread and callers never need to join it.
            if (!closed) ensureTrack(format.sampleRate, format.channels)
            while (!closed && !dead) {
                val chunk = queue.take(POLL_MILLIS)
                val started = if (timing != null) SystemClock.elapsedRealtime() else 0L
                if (timing != null && playing) {
                    val frames = if (chunk == null) queue.bufferedFrames else queue.remainingAfterTake
                    timing.observeQueue(frames * 1000 / format.sampleRate)
                }
                applyVolume(false)
                reportDrops()
                if (chunk == null) {
                    // 正在放时把解码器里晚出来的帧也写进去；放空暂停期间不取，免得提前把音轨拉起来。
                    if (playing) decoder?.let { drainQuietly(it, 0L) }
                    checkStarved()
                } else {
                    // AAC 输出可能还含上一输入帧，不能把压缩块边界当作 PCM 输出边界。
                    if (chunk.discontinuity && format.encoding == Encoding.PCM_16) smoother?.bridge()
                    when (format.encoding) {
                        Encoding.PCM_16 -> {
                            writePcm(chunk.data, 0, chunk.data.size)
                            pcmPool?.recycle(chunk.data)
                        }
                        Encoding.AAC -> decode(chunk.data)
                    }
                }
                // 这一块处理完再算：它已经在解码器或音轨里，不会漏算。
                refreshLatency()
                timing?.processed(SystemClock.elapsedRealtime() - started)
            }
        } catch (e: Exception) {
            fatal("${e.javaClass.simpleName}：${e.message}")
        } finally {
            try {
                release()
            } catch (e: Exception) {
                // 释放仍由 owner thread 完成；即使老 HAL 的 release 抛异常，也要把已结束状态
                // 暴露给上层，避免它把一个永远不会再消费输入的对象留在缓存里。
                rememberError("释放播放资源失败：${e.javaClass.simpleName}：${e.message}")
                dead = true
                DiagLog.w("OpenHC-DiagnosticSignal", "incident:audio_release_failure")
            } finally {
                released = true
            }
        }
    }

    private fun ensureTrack(sampleRate: Int, channels: Int): AudioTrack? {
        if (closed) return null
        val current = track
        if (current != null && trackRate == sampleRate && trackChannels == channels) return current
        releaseTrack()
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val frameBytes = 2 * channels
        val minimum = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) {
            fatal("系统不支持 ${sampleRate}Hz/$channels 声道的 16 位 PCM（getMinBufferSize=$minimum）")
            return null
        }
        val requested = tuning.trackBytes(sampleRate, frameBytes, minimum)
        val built = try {
            PcmTrack.build(usage, tuning.streamFor(usage), sampleRate, mask, requested, tuning.lowLatency)
        } catch (e: Exception) {
            fatal("建不起 AudioTrack：${e.javaClass.simpleName}：${e.message}")
            return null
        }
        val created = built.track
        track = created
        trackRate = sampleRate
        trackChannels = channels
        smoother = tuning.transitionMillis.takeIf { it > 0 }?.let { PcmTransitionSmoother(sampleRate, channels, it) }
        trackFrameBytes = frameBytes
        headWatch.reset()
        framesWritten = 0
        playing = false
        outputClock.reset()
        continuity = if (format.encoding == Encoding.PCM_16 && tuning.playbackMode == AudioPlaybackMode.STABLE &&
            usage in listOf(AudioUsage.MEDIA, AudioUsage.NAVIGATION, AudioUsage.ASSISTANT)) {
            PcmContinuity(sampleRate, requested / frameBytes)
        } else null
        silenceBuffer = continuity?.let { ByteArray(it.chunkFrames * frameBytes) } ?: ByteArray(0)
        latency = null
        applyVolume(true)
        emit(
            Event.TrackReady(
                sampleRate = sampleRate,
                frameBytes = frameBytes,
                minimumBytes = minimum,
                requestedBytes = requested,
                bufferFrames = io.github.gcbond.openhc.platform.compat.PlatformCompat.bufferSizeInFrames(created),
                capacityFrames = io.github.gcbond.openhc.platform.compat.PlatformCompat.bufferCapacityInFrames(created, frameBytes, requested),
                lowLatencyRequested = built.lowLatencyRequested,
                performanceMode = io.github.gcbond.openhc.platform.compat.PlatformCompat.performanceMode(created),
                attributesNote = built.route + "；系统音轨 ${created.sampleRate}Hz，设定播放速率 ${created.playbackRate}Hz",
            ),
        )
        return created
    }

    /**
     * 约每 250ms 算一次延迟拆分。硬件部分用 `getTimestamp`：它给出某一时刻正在输出的帧，按经过的时间推到此刻；
     * 没在播放或拿不到时间戳就记为未知，不估。
     */
    private fun refreshLatency() {
        val now = System.nanoTime()
        if (now - latencyAt < LATENCY_REFRESH_NANOS) return
        latencyAt = now
        val t = track ?: return
        val head = t.playbackHeadPosition.toLong() and UINT32
        if (head != playedFramesSnapshot) {
            playedFramesSnapshot = head
            lastPlayedAtMillis = SystemClock.elapsedRealtime()
        }
        if (!started) return
        val clockMillis = now / 1_000_000
        val received = inputClock.observe(clockMillis, inputFrameCounter.get())
        val consumed = if (playing) outputClock.observe(clockMillis, head) else null
        clockSnapshot = ClockSnapshot(clockMillis, received, consumed, trackRate, requestedVolume, playing,
            concealedFrames * 1000 / trackRate)
        // AudioTimestamp / getTimestamp 是 API 19 才有；4.1 上拿不到，硬件那一段记为未知。
        val stamp = if (playing) io.github.gcbond.openhc.platform.compat.PlatformCompat.timestamp(t) else null
        latency = AudioLatency.estimate(
            sampleRate = trackRate,
            queueFrames = queuedFramesAtTrackRate(),
            decoderFrames = decoderInFrames - decoderOutFrames,
            framesWritten = framesWritten,
            headPosition = head,
            timestampFrame = stamp?.first,
            timestampNanos = stamp?.second ?: 0L,
            nowNanos = System.nanoTime(),
        )
        trackUnderruns = io.github.gcbond.openhc.platform.compat.PlatformCompat.underrunCount(t)
    }

    /** 队列里的帧按输入采样率计；解码输出的采样率和输入不同时换算到音轨的采样率。 */
    private fun queuedFramesAtTrackRate(): Long {
        val frames = queue.bufferedFrames
        return if (trackRate == format.sampleRate) frames else frames * trackRate / format.sampleRate
    }

    /** 写一段 16 位小端 PCM；没在放就先开始放（数据已经攒够了才会到这里）。 */
    private fun writePcm(data: ByteArray, offset: Int, length: Int) {
        val t = track ?: return
        if (length == 0) return
        observePcm(data, offset, length)
        continuity?.let { flow ->
            writeContinuousPcm(t, flow, data, offset, length)
            return
        }
        val beginning = !playing
        val buffered = if (beginning) (queue.bufferedFrames + length / trackFrameBytes) * 1000 / trackRate else 0L
        if (!playing) {
            smoother?.reset()
            t.play()
            playing = true
        }
        smoother?.process(data, offset, length)
        val result = PcmWriteLoop.write(
            length = length, frameBytes = trackFrameBytes,
            closed = { closed },
            output = { done, count -> io.github.gcbond.openhc.platform.compat.PlatformCompat.writeBlocking(t, data, offset + done, count) },
            idle = { Thread.sleep(5) },
            clockMillis = { System.nanoTime() / 1_000_000 },
        )
        if (result.bytes > 0) headWatch.reset()
        framesWritten += result.bytes / trackFrameBytes
        recordWritten((result.bytes / trackFrameBytes).toLong())
        if (beginning && result.bytes > 0) {
            if (!started) {
                started = true
                emit(Event.Started(buffered))
            } else emit(Event.Resumed(buffered))
        }
        result.failure?.let { fatal(it) }
    }

    /** 先预填再 play，避免旧 HAL 空轨启动；短断供不清空、重置播放头。 */
    private fun writeContinuousPcm(t: AudioTrack, flow: PcmContinuity, data: ByteArray, offset: Int, length: Int) {
        val padded = flow.realData()
        if ((!playing && flow.primedFrames == 0) || padded > 0) smoother?.reset()
        smoother?.process(data, offset, length)
        var done = 0
        if (!playing) {
            val prefix = flow.prefillNeeded(length / trackFrameBytes) * trackFrameBytes
            val written = writeTrack(t, data, offset, prefix)
            flow.primed(written / trackFrameBytes)
            done += written
            if (dead || closed || !flow.ready) return
            t.play()
            playing = true
            outputClock.reset()
            val buffered = (queue.bufferedFrames + flow.primedFrames + (length - done) / trackFrameBytes) * 1000 / trackRate
            if (!started) { started = true; emit(Event.Started(buffered)) }
            else emit(Event.Resumed(buffered))
        }
        if (done < length) writeTrack(t, data, offset + done, length - done)
    }

    private fun writeTrack(t: AudioTrack, data: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val result = PcmWriteLoop.write(length, trackFrameBytes, { closed || dead },
            { done, count -> io.github.gcbond.openhc.platform.compat.PlatformCompat.writeBlocking(t, data, offset + done, count) },
            { Thread.sleep(5) }, { System.nanoTime() / 1_000_000 })
        if (result.bytes > 0) headWatch.reset()
        framesWritten += result.bytes / trackFrameBytes
        recordWritten((result.bytes / trackFrameBytes).toLong())
        result.failure?.let { fatal(it) }
        return result.bytes
    }

    /** 更新诊断计数；AudioTrack 仍只由播放线程接触。 */
    private fun recordWritten(frames: Long) {
        if (frames <= 0L) return
        writtenFramesSnapshot += frames
        lastWriteAtMillis = SystemClock.elapsedRealtime()
    }

    /** 在播放线程上统计少量 PCM 峰值信息，不保存或记录音频内容。 */
    private fun observePcm(data: ByteArray, offset: Int, length: Int) {
        val end = (offset + length).coerceAtMost(data.size)
        var peak = pcmPeakSnapshot ?: 0
        var clipped = 0L
        var index = offset
        while (index + 1 < end) {
            val raw = (data[index].toInt() and 0xff) or (data[index + 1].toInt() shl 8)
            val sample = if (raw and 0x8000 != 0) raw or -0x1_0000 else raw
            val magnitude = if (sample == Short.MIN_VALUE.toInt()) 32768 else kotlin.math.abs(sample)
            if (magnitude > peak) peak = magnitude
            if (sample == Short.MIN_VALUE.toInt() || sample == Short.MAX_VALUE.toInt()) clipped++
            index += 2
        }
        if (peak > (pcmPeakSnapshot ?: 0)) pcmPeakSnapshot = peak
        if (clipped > 0L) clippedSamplesSnapshot += clipped
    }

    /** 调用方要的音量变了（或刚建好音轨，[force]）就设到音轨上。 */
    private fun applyVolume(force: Boolean) {
        val t = track ?: return
        val volume = requestedVolume
        if (!force && volume == appliedVolume) return
        try {
            io.github.gcbond.openhc.platform.compat.PlatformCompat.setVolume(t, volume)
            appliedVolume = volume
        } catch (e: IllegalStateException) {
            // 音轨刚好在释放：下一块数据时再设。
        }
    }

    /** 队列空了：AudioTrack 里也快放完时暂停，等重新攒够再放。 */
    private fun checkStarved() {
        val t = track ?: return
        if (!playing || queue.bufferedFrames > 0) return headWatch.reset()
        val head = t.playbackHeadPosition.toLong() and UINT32
        val left = (framesWritten - head) and UINT32
        // Some old AudioTracks stop advancing while still reporting an unplayed tail.
        if (headWatch.stalled(head, SystemClock.elapsedRealtime())) {
            if (!queue.tryStarveIfStillEmpty()) return headWatch.reset()
            DiagLog.w("OpenHC-Audio", "playback_head_stalled pending_frames=$left")
            continuity?.paused()
            flushStarved(t)
            return
        }
        continuity?.let { flow ->
            val padding = flow.silenceNeeded(left)
            if (padding > 0) {
                // 固定大小 10ms 块；最后一块亦为整块（200ms 预算可整除）。
                smoother?.silence(silenceBuffer) ?: silenceBuffer.fill(0)
                val written = writeTrack(t, silenceBuffer, 0, padding * trackFrameBytes) / trackFrameBytes
                flow.padded(written)
                concealedFrames += written
                return
            }
            if (!flow.shouldPause(left)) return
            if (!queue.tryStarveIfStillEmpty()) return
            // 短静音已把尾部降至零；仅在长时间无数据后暂停，保留播放头与计数，不 flush。
            t.pause()
            playing = false
            outputClock.reset()
            flow.paused()
            emit(Event.Starved(queue.starvations))
            return
        }
        if (left > trackRate.toLong() * LOW_WATER_MILLIS / 1000) return
        if (!queue.tryStarveIfStillEmpty()) return
        flushStarved(t)
    }

    private fun flushStarved(t: AudioTrack) {
        t.pause()
        // 暂停后把音轨里还没播的残量丢掉：不丢的话，重新开始放时这块旧数据会被再送一遍，
        // 表现就是「同一句话重复好几遍」（实机踩到，微信语音通话尤其明显——它的数据断断续续，
        // 通话那一路的低延迟音轨又只有 100ms 左右缓冲，一次通话能放空好几次）。
        try {
            t.flush()
        } catch (e: Exception) {
            // 音轨刚好在释放：忽略。
        }
        // flush 之后播放头归零，之后按 framesWritten 算积压要跟着重来。
        headWatch.reset()
        framesWritten = 0
        playing = false
        outputClock.reset()
        emit(Event.Starved(queue.starvations))
    }

    private fun reportDrops() {
        val dropped = queue.droppedFrames
        if (dropped == reportedDropped) return
        val now = System.nanoTime() / 1_000_000
        // 连续突发时只汇总每秒一次，避免在音频线程上逐块同步写诊断文件。
        if (reportedDropped != 0L && now - dropReportAt < 1000) return
        reportedDropped = dropped
        dropReportAt = now
        emit(Event.Dropped(dropped, dropped * 1000 / format.sampleRate))
    }

    // ---------------- AAC ----------------

    private fun decode(unit: ByteArray) {
        // 不假设 ADTS 头就在载荷开头：鸿蒙 NEXT 会在前面加 12 字节私有头，见 AacConfig.findAdts。
        val found = AacConfig.findAdts(unit, 0, unit.size)
        val adts = found?.first
        // 找到头就从头的后面开始送；没找到就整包送（配置走 csd-0 的裸 AAC 帧就是这样）。
        val from = found?.let { it.second + it.first.headerLength } ?: 0
        val to = found?.let { it.second + it.first.frameLength } ?: unit.size
        if (to <= from) return
        if (decoderDiagnostics < DIAGNOSTIC_FRAMES) {
            decoderDiagnostics++
            val head = StringBuilder()
            for (i in 0 until minOf(24, unit.size)) head.append(String.format("%02x", unit[i]))
            DiagLog.i(
                "OpenHC-AacFrame",
                "[$usage] AAC 帧 #$decoderDiagnostics：整包 ${unit.size} 字节，" +
                    "ADTS=${if (adts != null) "在偏移 ${found!!.second}、头 ${adts.headerLength} 字节、帧长 ${adts.frameLength}、采样率 ${adts.sampleRate}、声道 ${adts.channelConfig}" else "没认出来"}，" +
                    "送解码器 [$from, $to) 共 ${to - from} 字节；前 ${minOf(24, unit.size)} 字节=$head",
            )
        }
        val codec = decoder ?: createDecoder(adts) ?: return
        try {
            val index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (index >= 0) {
                val input: ByteBuffer = io.github.gcbond.openhc.platform.compat.PlatformCompat.inputBuffer(codec, index) ?: return
                input.clear()
                input.put(unit, from, to - from)
                codec.queueInputBuffer(index, 0, to - from, presentationUs, 0)
                presentationUs += AacConfig.SAMPLES_PER_FRAME * 1_000_000L / format.sampleRate
                decoderInFrames += AacConfig.SAMPLES_PER_FRAME
            }
            // 刚送进去的这一帧给解码器几毫秒解出来，马上写进音轨；否则它要在解码器里等下一包，起播缓冲白白少一截。
            drain(codec, OUTPUT_WAIT_US)
        } catch (e: Exception) {
            decoderFailed("解码出错：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun drainQuietly(codec: MediaCodec, waitUs: Long) {
        try {
            drain(codec, waitUs)
        } catch (e: Exception) {
            decoderFailed("解码出错：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun createDecoder(adts: AacConfig.Adts?): MediaCodec? {
        if (decoderErrors >= MAX_DECODER_ERRORS) return null
        val csd = adts?.audioSpecificConfig() ?: AacConfig.audioSpecificConfig(format.sampleRate, format.channels)
        val rate = adts?.sampleRate ?: format.sampleRate
        val channels = if (adts != null && adts.channelConfig in 1..2) adts.channelConfig else format.channels
        return try {
            val mediaFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels)
            mediaFormat.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(mediaFormat, null, null, 0)
            codec.start()
            decoder = codec
            codec
        } catch (e: Exception) {
            decoderFailed("建不起 AAC 解码器：${e.javaClass.simpleName}：${e.message}")
            null
        }
    }

    /** 取出解码器里已经解好的 PCM 写进音轨。第一次最多等 [waitUs]，拿到一块之后不再等。 */
    private fun drain(codec: MediaCodec, waitUs: Long) {
        var wait = waitUs
        while (!closed) {
            val index = codec.dequeueOutputBuffer(info, wait)
            when {
                index >= 0 -> {
                    wait = 0L
                    if (info.size > 0) {
                        val output = io.github.gcbond.openhc.platform.compat.PlatformCompat.outputBuffer(codec, index)
                        if (output != null) {
                            if (pcm.size < info.size) pcm = ByteArray(info.size)
                            output.position(info.offset)
                            output.get(pcm, 0, info.size)
                            decoderOutFrames += info.size / trackFrameBytes
                            writePcm(pcm, 0, info.size)
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val out = codec.outputFormat
                    val rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    val channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    emit(Event.OutputFormat(rate, channels))
                    if (channels in 1..2) ensureTrack(rate, channels) else fatal("解码输出 $channels 声道，不支持")
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                // 其余（老接口的输出缓冲变化）不用处理。
            }
        }
    }

    private fun decoderFailed(detail: String) {
        decoderErrors++
        releaseDecoder()
        decoderInFrames = 0
        decoderOutFrames = 0
        val fatal = decoderErrors >= MAX_DECODER_ERRORS
        rememberError(detail)
        if (fatal) {
            dead = true
            DiagLog.w("OpenHC-DiagnosticSignal", "incident:audio_fatal")
        }
        emit(Event.Failed(detail, fatal))
    }

    // ---------------- 收尾 ----------------

    private fun fatal(detail: String) {
        dead = true
        rememberError(detail)
        DiagLog.w("OpenHC-DiagnosticSignal", "incident:audio_fatal")
        emit(Event.Failed(detail, fatal = true))
    }

    private fun rememberError(detail: String) {
        // 错误只用于结构化诊断，截断避免 HAL 返回超长文本挤掉现场进度信息。
        errorSnapshot = detail.take(MAX_ERROR_LENGTH)
    }

    private fun release() {
        releaseDecoder()
        releaseTrack()
    }

    private fun releaseDecoder() {
        val codec = decoder ?: return
        decoder = null
        try {
            codec.stop()
        } catch (e: Exception) {
            // 已经坏掉的解码器 stop 也可能抛，照样释放。
        }
        try {
            codec.release()
        } catch (e: Exception) {
            // 忽略。
        }
    }

    private fun releaseTrack() {
        val t = track ?: return
        track = null
        playing = false
        try {
            t.pause()
            t.flush()
        } catch (e: Exception) {
            // 忽略。
        }
        try {
            t.release()
        } catch (e: RuntimeException) {
            rememberError("释放 AudioTrack 失败：${e.javaClass.simpleName}：${e.message}")
        }
    }

    private fun emit(event: Event) {
        try {
            listener.onAudioPlayerEvent(event)
        } catch (e: Exception) {
            // 回调自己的问题不影响播放。
        }
    }

    private companion object {
        const val POLL_MILLIS = 10L
        const val LATENCY_REFRESH_NANOS = 250_000_000L

        /** AudioTrack 里剩下不到这么多毫秒、队列又空着，就算放空。 */
        const val LOW_WATER_MILLIS = 10L
        const val INPUT_TIMEOUT_US = 10_000L

        /** 送进一帧后等它解出来的上限。 */
        const val OUTPUT_WAIT_US = 5_000L
        const val MAX_DECODER_ERRORS = 5
        private const val MAX_ERROR_LENGTH = 160

        /** 打印前几帧 AAC 的字节诊断，用来定位「解码器一直报 0x4004」这类帧格式问题。 */
        private const val DIAGNOSTIC_FRAMES = 6
        const val PCM_SCRATCH = 16 * 1024
        const val UINT32 = 0xFFFF_FFFFL
    }
}
