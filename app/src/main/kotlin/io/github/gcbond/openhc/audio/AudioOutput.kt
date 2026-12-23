package io.github.gcbond.openhc.audio

import android.content.Context
import android.os.SystemClock
import io.github.gcbond.openhc.core.dmsdp.audio.AudioBus
import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEndReason
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.AudioPacket
import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.CarAudioFocus
import io.github.gcbond.openhc.core.dmsdp.audio.ControlAudioSupersede
import io.github.gcbond.openhc.core.dmsdp.audio.PcmByteOrder
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneAudioFocus
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneCallPhase
import io.github.gcbond.openhc.platform.media.AudioFocusController
import io.github.gcbond.openhc.platform.media.AudioFocusPolicy
import io.github.gcbond.openhc.platform.media.AudioPlayer
import io.github.gcbond.openhc.platform.media.AudioTuning
import io.github.gcbond.openhc.platform.media.AudioUsage
import io.github.gcbond.openhc.platform.compat.DiagLog
import io.github.gcbond.openhc.platform.media.CallVolumeGate
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.DiagnosticLog
import java.io.Closeable
import java.util.EnumMap

/**
 * 一次连接的声音出口：接会话的音频回调（都在协议线程上），按数据会话里的每一路（SSRC）和它该放的通道各建一个
 * [AudioPlayer]：媒体、导航、提示与语音、通话各用各的音轨用途，导航放完不影响音乐。调试构建顺带把原始字节和识别结果
 * 写进抓包文件（[AudioCapture]）。日志标签 `OpenHC-Audio`。
 *
 * - 播放器在这一路第一包音频到来时才建（采样参数取自那次数据会话，编码按载荷判断的实际编码），数据会话结束或数据连接断开就关。
 *   识别时判为「不像声音」的载荷不放，免得放出噪声。缓冲参数在连接开始时读一次设置。
 * - 音频焦点（[AudioFocusController]）：手机的焦点消息、各路开始和停止出声、手机的通话状态（来电 / 通话中 / 挂断）和
 *   语音助手状态交给它，它决定申请和放弃；车机别的应用抢走焦点时它让我们压低或静音，并经 [tellPhone] 告诉手机暂停或恢复；
 *   来电和通话中媒体在本地静音，挂断后恢复。
 * - 声明 PCM 时的判定（[AudioEvent.CodecVerdict]）按手机记进设置（[AudioPreferences.recordPcmVerdict]），
 *   「不出声」的手机下次连接改声明 AAC。
 * - 每一路每 [STATS_EVERY] 包记一行统计，带我们这边的延迟拆分。
 */
internal class AudioOutput(
    context: Context,
    private val attemptId: Int,
    /** 无线连接：音乐和导航多垫 缓冲（[AudioTuning.forWirelessPlayback]），电话、提示与语音、铃声不垫。 */
    private val wireless: Boolean = false,
    /** 我们是不是在替手机拿着媒体焦点，变化时在焦点线程上回调（媒体按钮会话跟着它建和关）。 */
    private val mediaFocusChanged: (Boolean) -> Unit = {},
    /** 把车机的焦点变化告诉手机（实现方投到协议线程上发）。 */
    private val tellPhone: (CarAudioFocus) -> Unit,
) : AudioStreamListener, Closeable {
    private val app: Context = context.applicationContext ?: context
    private val lock = Any()
    private val prefs = AudioPreferences(app)
    private val tuning: AudioTuning = prefs.playbackTuning()
    private val performanceToken = AudioPerformanceStore.begin(attemptId)
    private var performanceAt = 0L
    private val playbackFailures = java.util.concurrent.atomic.AtomicInteger()

    /** 抓包到第一次有音频回调时才建（没声明扬声器、手机没要声音的连接不用开线程和文件）。 */
    private var capture: AudioCapture? = null

    /** 一路一个播放器：键是（数据会话、SSRC、通道）。 */
    private val streams = LinkedHashMap<StreamKey, Stream>()
    private val unsupportedSessions = HashSet<String>()
    /** fatal 播放器替换次数和冷却状态，按一路保留，避免坏 HAL 触发无界重建。 */
    private val recoveryStates = HashMap<StreamKey, AudioRecoveryState>()
    /** 旧播放器还没在自己的线程完成 native 释放时，禁止并发建新播放器。 */
    private val releaseGate = AudioReleaseGate<StreamKey, Stream>(
        requestClose = { it.finish() },
        isReleased = { it.player.isReleased },
    )
    private val recoveryLogAt = HashMap<StreamKey, Long>()
    private val recoveryExhaustedSignals = HashSet<StreamKey>()

    /** 焦点决定的各用途音量（新建的播放器也照这个设）。 */
    private val volumes = EnumMap<AudioUsage, Float>(AudioUsage::class.java)

    /** 最近一次收到控制连接上的声音的时间（elapsedRealtime）；在 [lock] 里读写。 */
    private var lastControlAudioAt = Long.MIN_VALUE / 2

    /** 最近一次收到数据连接上声音的时间（elapsedRealtime），从没收到过是 [ControlAudioSupersede.NEVER]；在 [lock] 里读写。 */
    private var lastDataAudioAt = ControlAudioSupersede.NEVER

    /** 因为控制连接那一路是重复的、被丢掉的包数（统计行里显示）。 */
    private var supersededPackets = 0L
    private var focus: AudioFocusController? = null
    private var closed = false
    private var muted = 0L

    /**
     * 视频是不是在播（决定音乐用厚缓冲还是薄缓冲）。
     *
     * 视频链路只要十几毫秒，音频厚缓冲却要一秒多，差一秒就是音画不同步（实测安卓 9 车机播视频时很明显）。
     * 播视频时音乐改用薄缓冲，纯听音乐时用厚缓冲保证不断音。
     */
    @Volatile
    private var videoActive = false

    /**
     * 一个播放器对应的一路声音。[lane] 是这一路的编号（[AudioPacket.lane]，见 [AudioBus.lane]）：手机往一路声音里混进
     * 提示音之类时，SSRC 高 16 位的用途会变（例如 1 → 4097、1 → 0），SSRC 的附加标志位也会来回换，这些都还是同一路，
     * 要接着用原来的播放器，不然会同时有两个播放器交替放空。载荷带包尾路号时只按包尾分路。用途变了要换声道时 [route]
     * 不同，照样分开。
     */
    private data class StreamKey(val dataSessionId: String, val lane: Long, val route: AudioRoute)

    /** 一路声音。[sounding] 跟着播放器的「开始出声 / 放空」走，焦点按它算这个用途还在不在响。 */
    private inner class Stream(val key: StreamKey, val usage: AudioUsage) : AudioPlayer.Listener {
        val gapTrace = AudioGapTrace()
        lateinit var player: AudioPlayer
        var packets = 0L
        var pcmFrames = 0L
        @Volatile var fatalFailure: String? = null
        private var sounding = false
        private var finished = false

        override fun onAudioPlayerEvent(event: AudioPlayer.Event) {
            if (event is AudioPlayer.Event.Failed) playbackFailures.incrementAndGet()
            if (event is AudioPlayer.Event.Failed && event.fatal) {
                fatalFailure = event.detail
            }
            DiagnosticLog.log(TAG, "[$attemptId] ${label()}播放器：$event")
            when (event) {
                is AudioPlayer.Event.Started, is AudioPlayer.Event.Resumed -> {
                    sound(true)
                }
                is AudioPlayer.Event.Starved -> sound(false)
                is AudioPlayer.Event.Failed -> if (event.fatal) sound(false)
                else -> Unit
            }
        }

        /**
         * 播放器线程和关闭它的线程都会调：在这一路的锁里翻状态并交给焦点控制（它只是投递，不阻塞），保证同一路的
         * 开始、停止按顺序到。锁的先后固定是「这一路 → [lock]」，持有 [lock] 时不碰这一路的锁。关掉之后不再算出声。
         */
        @Synchronized
        fun sound(on: Boolean) {
            if (on == sounding || (on && finished)) return
            sounding = on
            // 通话那一路在响时，车机音量键要改成调通话音量（见 [CallVolumeGate]）。跟焦点无关，先报。
            if (usage == AudioUsage.CALL) CallVolumeGate.setCallTrack(this@AudioOutput, on)
            val controller = focusController() ?: return
            if (on) controller.soundStarted(usage) else controller.soundStopped(usage)
        }

        /** 关掉这一路。不要在持有 [lock] 时调用。 */
        fun finish() {
            synchronized(this) { finished = true }
            try {
                sound(false)
            } finally {
                player.close()
            }
            // close() 只发停止请求；资源仍由 AudioPlayer 自己的 owner thread 释放。
            // 替换、RESETUP 和格式切换把尚未完成的对象放进 release gate，由后续新包轮询 isReleased，
            // 不在协议线程上 join native 播放线程。
        }

        fun label(): String = "${key.route.label}（${AudioBus.laneLabel(key.lane)}）"
    }

    override fun onAudioEvent(event: AudioEvent) {
        DiagnosticLog.log(TAG, "[$attemptId] $event")
        capture()?.onEvent(event)
        when (event) {
            is AudioEvent.PhoneFocus -> onPhoneFocus(event.message)
            is AudioEvent.PhoneCallState -> {
                val phase = when (event.phase) {
                    PhoneCallPhase.IDLE -> AudioFocusPolicy.CallPhase.IDLE
                    PhoneCallPhase.RINGING -> AudioFocusPolicy.CallPhase.RINGING
                    PhoneCallPhase.ACTIVE -> AudioFocusPolicy.CallPhase.ACTIVE
                    null -> null
                }
                if (phase != null) {
                    // 手机报来电 / 通话中：车机音量键改成调通话音量（见 [CallVolumeGate]）。
                    CallVolumeGate.setCallPhase(this, phase != AudioFocusPolicy.CallPhase.IDLE)
                    focusController()?.callStateChanged(phase)
                }
            }
            is AudioEvent.PhoneVoiceState -> focusController()?.assistantStateChanged(event.active)
            is AudioEvent.StreamRouted ->
                if (event.unknownUsage) DiagnosticLog.log(TAG, "[$attemptId] SSRC ${event.ssrc} 带的用途 ${event.usage} 不认识，按媒体放")
            is AudioEvent.CodecVerdict -> onVerdict(event)
            is AudioEvent.TransportFallback -> event.phone?.let { phone ->
                prefs.addUdpPhone(phone)
                DiagnosticLog.log(TAG, "[$attemptId] $event；记下这台手机，下次连接直接用 UDP")
            }
            is AudioEvent.Ended -> {
                stopSession(event.stream.dataSessionId, "数据会话结束（${event.reason.label}）")
                // 手机拆掉数据会话就是不放了：焦点一并放掉（通话中的通话焦点除外），它重新出声时会再要；被新的替换时不放。
                // 例外：声音正在走控制连接时（老鸿蒙），手机每隔几秒就拆一次没连上的数据会话，声音却一直在放，这时不放焦点，
                // 焦点跟着控制连接那一路的出声、停声走。只看最近 [CONTROL_AUDIO_ACTIVE_MS] 内有没有收到：纯血鸿蒙只在数据连接
                // 连上前从控制连接送一点，之后照常放焦点。
                if (event.reason == AudioEndReason.PEER_TEARDOWN || event.reason == AudioEndReason.LISTEN_FAILED) {
                    val since = SystemClock.elapsedRealtime() - synchronized(lock) { lastControlAudioAt }
                    if (since > CONTROL_AUDIO_ACTIVE_MS) synchronized(lock) { focus }?.dataSessionEnded()
                }
            }
            is AudioEvent.PeerClosed -> stopSession(event.stream.dataSessionId, "数据连接断开")
            else -> Unit
        }
    }

    override fun onAudioRawData(stream: AudioStreamInfo, data: ByteArray, offset: Int, length: Int) {
        capture()?.onRawData(stream, data, offset, length)
    }

    override fun onAudioPacket(packet: AudioPacket) {
        val stale = ArrayList<Stream>(0)
        try {
            deliver(packet, stale)
        } finally {
            for (stream in stale) {
                finishStale(stream)
            }
        }
    }

    /** 在 [lock] 里找到（或建好）这一路、送进播放器；要关掉的旧播放器放进 [stale]，由调用方出锁之后关。 */
    private fun deliver(packet: AudioPacket, stale: MutableList<Stream>) {
        synchronized(lock) {
            if (closed) return
            if (!packet.playable) {
                muted++
                if (muted == 1L) DiagnosticLog.log(TAG, "[$attemptId] 载荷不像声音（多半还有一层没解开），静音不放；看分帧识别的日志和抓包")
                return
            }
            val control = packet.stream.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID)
            val now = SystemClock.elapsedRealtime()
            if (control) {
                lastControlAudioAt = now
            } else {
                lastDataAudioAt = now
            }
            // 数据连接已经在送声音时，控制连接那一路送的是同一份声音，丢掉，免得两个播放器各放一遍（见 ControlAudioSupersede）。
            if (ControlAudioSupersede.drop(control, now, lastDataAudioAt)) {
                supersededPackets++
                if (supersededPackets == 1L) {
                    // 之前从控制连接建出来的播放器也一起关掉：它里面还攒着同一份声音的旧数据，留着会继续放一遍。
                    val dup = streams.values.filter { it.key.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID) }
                    for (stream in dup) retireLocked(stream, stale)
                    DiagnosticLog.log(
                        TAG,
                        "[$attemptId] 数据连接已经在送声音，控制连接那一路是重复的，丢掉不放" +
                            if (dup.isEmpty()) "（累计在统计里）" else "（关掉控制连接的 ${dup.size} 个播放器）",
                    )
                }
                return
            }
            val stream = streamFor(packet, stale) ?: return
            val target = stream.player
            stream.gapTrace.observe(now, packet.sequence, packet.timestamp, packet.ssrc)?.let {
                DiagnosticLog.log(TAG, "[$attemptId] ${packet.route} $it")
            }
            target.recordArrival(now)
            if (packet.codec == AudioCodec.PCM) stream.pcmFrames += packet.length / target.format.frameBytes
            when (packet.codec) {
                AudioCodec.PCM -> target.queuePcm(
                    packet.data, packet.offset, packet.length, packet.byteOrder == PcmByteOrder.BIG_ENDIAN,
                )
                AudioCodec.AAC -> target.queueAac(packet.data, packet.offset, packet.length)
            }
            stream.packets++
            publishPerformanceLocked()
            if (stream.packets % STATS_EVERY == 0L) {
                val underruns = target.trackUnderruns?.let { "，音轨欠载 $it 次" } ?: ""
                val dup = if (supersededPackets > 0) "，控制连接重复丢 $supersededPackets 包" else ""
                DiagnosticLog.log(
                    TAG,
                    "[$attemptId] ${stream.label()}已送进播放器 ${stream.packets} 包（静音 $muted$dup）；${target.latency ?: "延迟还没测到"}；" +
                        "起播压回丢 ${target.startTrimmedMillis}ms，削峰丢 ${target.trimmedMillis}ms（${target.trimmedChunks} 块），" +
                        "突发超限丢 ${target.droppedMillis}ms，放空 ${target.starvations} 次$underruns；${target.clockDiagnostic}；" +
                        "源序号=${packet.sequence}，RTP时间戳=${packet.timestamp}，包长=${packet.length}B，累计PCM帧=${stream.pcmFrames}${target.takeTimingReport()}",
                )
                DiagLog.i(
                    TAG,
                    "[$attemptId] audio_progress lane=${stream.label()} format=${target.format} " +
                        "input_frames=${target.inputFrames} queue_frames=${target.queuedFrames} " +
                        "input_age_ms=${target.inputAgeMillis ?: "na"} " +
                        "queue_ms=${target.queuedMillis} written_frames=${target.writtenFrames} " +
                        "played_frames=${target.playedFrames} progress_age_ms=${target.progressAgeMillis ?: "na"} " +
                        "write_age_ms=${target.writeAgeMillis ?: "na"} " +
                        "playback_head_age_ms=${target.playbackHeadAgeMillis ?: "na"} " +
                        "error=${target.lastError ?: "none"} pcm_peak=${target.pcmPeak ?: "na"} " +
                        "clipped_samples=${target.clippedSamples}",
                )
            }
        }
    }

    /**
     * 视频开始/停止出帧时由视频侧调用。
     *
     * 只影响**之后新建**的音乐播放器：已经在播的播放器换缓冲要重建音轨，会断一下声音，比不同步更难受。
     * 实际使用中投屏时视频流一直在，第一个音乐播放器建出来就是对的。
     */
    fun onVideoActive(active: Boolean) {
        if (videoActive == active) return
        videoActive = active
        DiagnosticLog.log(TAG, "[$attemptId] 视频${if (active) "开始出帧，音乐改用薄缓冲（保证音画同步）" else "停止出帧，音乐恢复厚缓冲"}")
    }

    /** 连接结束：停掉播放、放掉焦点、写完抓包。只在调度线程上调用（执行器已经停了，不会再有回调）。 */
    override fun close() {
        val all = synchronized(lock) {
            if (closed) return
            closed = true
            publishPerformanceLocked(force = true)
            AudioPerformanceStore.end(performanceToken)
            streams.values.toList().also {
                streams.clear()
                recoveryStates.clear()
                releaseGate.clear()
                recoveryLogAt.clear()
                recoveryExhaustedSignals.clear()
            }
        }
        for (stream in all) stream.finish()
        // 连接收尾：把「在通话」的标记撤掉，音量键交还系统。
        CallVolumeGate.clear(this)
        // 各路的「停止出声」已经投给焦点控制；它在这些之后放掉全部焦点、停线程。
        synchronized(lock) { focus.also { focus = null } }?.close()
        synchronized(lock) { capture }?.close()
    }

    // ---------------- 内部 ----------------

    /** 调用方持有 lock；每秒最多两份，不逐包格式化日志或分配统计对象。 */
    private fun publishPerformanceLocked(force: Boolean = false) {
        if (!force && !AudioPerformanceStore.observing) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - performanceAt < 500) return
        performanceAt = now
        AudioPerformanceStore.publish(performanceToken, AudioPerformance(
            attemptId, now, !closed, streams.values.map { stream ->
                val player = stream.player
                AudioLanePerformance(stream.usage.label, player.tuning.playbackMode.key,
                    player.queuedMillis, player.latency, player.starvations, player.droppedMillis,
                    player.trimmedMillis + player.startTrimmedMillis, player.trackUnderruns,
                    player.format.toString(), stream.packets,
                    inputFrames = player.inputFrames,
                    inputAgeMillis = player.inputAgeMillis,
                    writtenFrames = player.writtenFrames,
                    playedFrames = player.playedFrames,
                    progressAgeMillis = player.progressAgeMillis,
                    lastError = player.lastError,
                    pcmPeak = player.pcmPeak,
                    clippedSamples = player.clippedSamples,
                    writeAgeMillis = player.writeAgeMillis,
                    playbackHeadAgeMillis = player.playbackHeadAgeMillis,
                )
            }, playbackFailures.get(),
        ))
    }

    private fun capture(): AudioCapture? = synchronized(lock) {
        if (closed) return null
        capture ?: AudioCaptureFactory.create(app, attemptId).also { capture = it }
    }

    /** 焦点控制在第一次用到时才建（没有声音的连接不开线程）。连接关掉之后为 null。 */
    private fun focusController(): AudioFocusController? = synchronized(lock) {
        focus ?: if (closed) null else AudioFocusController(app, FocusListener()).also { focus = it }
    }

    private inner class FocusListener : AudioFocusController.Listener {
        override fun onVolume(usage: AudioUsage, volume: Float) {
            synchronized(lock) {
                volumes[usage] = volume
                for (stream in streams.values) if (stream.usage == usage) stream.player.setVolume(volume)
            }
        }

        override fun onPhoneChange(change: AudioFocusPolicy.PhoneChange) {
            val message = when (change) {
                AudioFocusPolicy.PhoneChange.GAINED -> CarAudioFocus.GAINED
                AudioFocusPolicy.PhoneChange.LOST -> CarAudioFocus.LOST
                AudioFocusPolicy.PhoneChange.LOST_TRANSIENT -> CarAudioFocus.LOST_TRANSIENT
                AudioFocusPolicy.PhoneChange.DUCK -> CarAudioFocus.DUCK
            }
            if (synchronized(lock) { closed }) return
            tellPhone(message)
        }

        override fun onLog(message: String) {
            DiagnosticLog.log(TAG, "[$attemptId] $message")
        }

        override fun onMediaFocus(held: Boolean) {
            mediaFocusChanged(held)
        }
    }

    /**
     * 手机的焦点消息交给焦点控制，带着手机要的焦点类型（不分流的手机播报导航时要的是「短暂、压低别人」，
     * 不能因此长期拿走车机收音机的焦点）。分流消息按它的用途。老式消息（type 1～5）：通话、铃声按各自的用途
     * （它们本来就是单独一路）；别的用途手机不分流时混在媒体里，一律当媒体——只有说的确实是媒体（或用途不明）的放弃
     * 才放媒体焦点，免得别的用途的放弃把音乐的焦点放掉。
     */
    private fun onPhoneFocus(message: PhoneAudioFocus) {
        val route = message.route
        val usage = when {
            message.split -> route?.let { usageOf(it) } ?: return
            route == AudioRoute.CALL || route == AudioRoute.RINGTONE -> usageOf(route)
            else -> AudioUsage.MEDIA
        }
        val controller = focusController() ?: return
        when (message.action) {
            PhoneAudioFocus.Action.REQUEST ->
                controller.phoneRequested(usage, AudioFocusPolicy.Gain.ofPhoneFocusType(message.focusType))
            PhoneAudioFocus.Action.ABANDON ->
                if (message.split || usage != AudioUsage.MEDIA || route == null || route == AudioRoute.MEDIA) {
                    controller.phoneAbandoned(usage)
                }
            PhoneAudioFocus.Action.ABANDON_ALL -> controller.phoneAbandonedAll()
            PhoneAudioFocus.Action.POLICY, PhoneAudioFocus.Action.OTHER -> Unit
        }
    }

    private fun onVerdict(event: AudioEvent.CodecVerdict) {
        val phone = event.phone ?: return
        val record = prefs.recordPcmVerdict(phone.key, phone.name, event.verdict, System.currentTimeMillis())
        val outcome = when {
            record.useAac -> "这台手机下次连接改声明 AAC（设置页「声音」里能看到、能恢复）"
            event.verdict.failure -> "连续不出声 ${record.failures} 次，出过声的手机要连续 2 次才改用 AAC"
            else -> "记下：这台手机能用 PCM"
        }
        DiagnosticLog.log(TAG, "[$attemptId] $phone：${event.verdict.label}；$outcome")
    }

    /**
     * 这一路的播放器：没有就建（格式取自数据会话，编码按载荷判断）。放不了的数据会话返回 null。
     * 编码变了的旧播放器从表里拿掉、放进 [stale]（持有 [lock] 时不关它）。
     */
    private fun streamFor(packet: AudioPacket, stale: MutableList<Stream>): Stream? {
        val info = packet.stream
        val key = StreamKey(info.dataSessionId, packet.lane, packet.route)
        if (info.dataSessionId in unsupportedSessions) return null
        val encoding = encodingOf(packet.codec)
        if (encoding == AudioPlayer.Encoding.PCM_16 && info.bitsPerSample != 16) {
            return unsupported(info, "只支持 16 位 PCM，手机给的是 ${info.bitsPerSample} 位")
        }
        val format = try {
            AudioPlayer.Format(info.sampleRate, info.channels, encoding)
        } catch (e: IllegalArgumentException) {
            return unsupported(info, e.message ?: "格式不支持")
        }
        val now = SystemClock.elapsedRealtime()
        streams[key]?.let { existing ->
            val sameFormat = sameFormat(existing.player.format, format)
            if (existing.player.isDead || existing.fatalFailure != null) {
                // 只在“已确认 fatal + 新有效包 + 格式仍一致”时走本地恢复。格式改变是
                // 正常的会话重建路径，但也必须先等旧 dead 播放线程完成 owner-thread 释放。
                if (!sameFormat) {
                    retireLocked(existing, stale)
                    DiagnosticLog.log(TAG, "[$attemptId] fatal 播放器格式已变，先收尾旧播放器再按新格式重建")
                    return null
                }
                val state = recoveryStates[key] ?: AudioRecoveryState()
                when (AudioRecoveryPolicy.decideFatal(true, state, now)) {
                    AudioRecoveryDecision.ALLOW -> {
                        recoveryStates[key] = AudioRecoveryPolicy.recordAttempt(state, now)
                        retireLocked(existing, stale)
                        DiagnosticLog.log(
                            TAG,
                            "[$attemptId] ${existing.label()}确认 fatal，收到新有效包；" +
                                "安排第 ${state.attempts + 1}/${AudioRecoveryPolicy.MAX_ATTEMPTS} 次本地播放器替换" +
                                "（${existing.fatalFailure ?: existing.player.lastError ?: "无错误详情"}）",
                        )
                        return null
                    }
                    AudioRecoveryDecision.COOLDOWN -> {
                        logRecoveryLocked(key, "fatal 播放器仍在冷却，丢弃送往 dead 对象的新包", now)
                        return null
                    }
                    AudioRecoveryDecision.LIMIT -> {
                        if (recoveryExhaustedSignals.add(key)) {
                            DiagLog.w("OpenHC-DiagnosticSignal", "incident:audio_recovery_exhausted")
                        }
                        logRecoveryLocked(key, "fatal 播放器替换次数已耗尽，保留格式并等待会话结束", now)
                        return null
                    }
                    AudioRecoveryDecision.NOT_FATAL -> return null
                }
            }
            if (sameFormat) return existing
            // 非 fatal 的格式切换也必须先走旧播放器的 owner-thread release gate；否则
            // 当前包会在 finally 关闭旧对象之前建出新对象，两个 native owner 可能短暂并行。
            retireLocked(existing, stale)
            DiagnosticLog.log(TAG, "[$attemptId] 播放器格式改变，先收尾旧播放器再按新格式重建")
            return null
        }

        when (releaseGate.beforeCreate(key)) {
            AudioReleaseGateDecision.WAIT -> {
                logRecoveryLocked(key, "等待旧播放器 owner thread 释放 native 资源", now)
                return null
            }
            AudioReleaseGateDecision.READY -> Unit
        }

        recoveryStates[key]?.let { state ->
            when (AudioRecoveryPolicy.decideReplacement(state, now)) {
                AudioRecoveryDecision.COOLDOWN -> {
                    logRecoveryLocked(key, "本地播放器替换处于冷却，暂不建新音轨", now)
                    return null
                }
                AudioRecoveryDecision.LIMIT -> {
                    // 当前策略不会在 awaitingReplacement 阶段返回 LIMIT；保留分支是为了
                    // 让未来调整预算时仍然安全地不建无限播放器。
                    logRecoveryLocked(key, "本地播放器替换预算已耗尽，暂不建新音轨", now)
                    return null
                }
                AudioRecoveryDecision.ALLOW ->
                    recoveryStates[key] = AudioRecoveryPolicy.replacementCreated(state)
                AudioRecoveryDecision.NOT_FATAL -> Unit
            }
        }
        val usage = usageOf(packet.route)
        val stream = Stream(key, usage)
        // 播视频时音乐不垫：垫下去就是一秒的音画不同步。纯听音乐时垫（无线还要再多垫一点）。
        val videoThin = videoActive && usage == AudioUsage.MEDIA
        val cushioned = wireless && !videoThin && (usage == AudioUsage.MEDIA || usage == AudioUsage.NAVIGATION)
        stream.player = AudioPlayer(format, stream, if (cushioned) tuning.forWirelessPlayback() else tuning, usage)
        volumes[usage]?.let { stream.player.setVolume(it) }
        streams[key] = stream
        DiagnosticLog.log(
            TAG,
            "[$attemptId] 建播放器：${stream.label()}，$format，音轨用途 ${usage.label}" +
                "（按载荷判断是 ${packet.codec.label}，声明的是 ${info.codec.label}）；${stream.player.tuning}",
        )
        return stream
    }

    private fun sameFormat(left: AudioPlayer.Format, right: AudioPlayer.Format): Boolean =
        AudioRecoveryPolicy.retainsFormat(
            left.sampleRate,
            left.channels,
            left.encoding.name,
            right.sampleRate,
            right.channels,
            right.encoding.name,
        )

    /**
     * 在 [lock] 内把旧流从活动表移出并先登记 release gate，再由调用方出锁后 close。
     * 先登记很重要：RESETUP、格式切换和控制流去重都可能在 close 尚未调度到 owner thread
     * 前收到同一个 key 的新包；新包只能观察 gate，不能建并行的 native 播放器。
     */
    private fun retireLocked(stream: Stream, stale: MutableList<Stream>) {
        if (streams[stream.key] !== stream) return
        if (!releaseGate.register(stream.key, stream)) return
        streams.remove(stream.key)
        stale += stream
    }

    /**
     * 关闭旧流并更新 release gate；不等待 owner thread。该方法只在协议线程出锁后调用。
     * 若 close 后仍未释放，保留同一个播放器，后续新包通过 [isReleased] 再次检查。
     */
    private fun finishStale(stream: Stream) {
        // close() can clear the gate while this packet's finally block is still pending. In
        // that race the old stream is no longer owned by the table, so close it directly; the
        // operation is idempotent and still never waits for its playback thread.
        if (!releaseGate.requestClose(stream.key, stream)) stream.finish()
        synchronized(lock) {
            when (releaseGate.beforeCreate(stream.key)) {
                AudioReleaseGateDecision.WAIT -> {
                    logRecoveryLocked(
                        stream.key,
                        "旧播放器仍在收尾，暂不建替代播放器",
                        SystemClock.elapsedRealtime(),
                    )
                }
                AudioReleaseGateDecision.READY -> Unit
            }
        }
    }

    /** 仅在 [lock] 内调用；同一原因最多约每秒记一条，避免 dead 队列刷屏。 */
    private fun logRecoveryLocked(key: StreamKey, message: String, now: Long) {
        val last = recoveryLogAt[key]
        if (last != null && last != Long.MIN_VALUE && now - last < RECOVERY_LOG_SPACING_MILLIS) return
        recoveryLogAt[key] = now
        DiagnosticLog.log(TAG, "[$attemptId] 音频恢复：$message")
    }

    private fun unsupported(stream: AudioStreamInfo, why: String): Stream? {
        unsupportedSessions += stream.dataSessionId
        DiagnosticLog.log(TAG, "[$attemptId] 放不了这次的声音：$why")
        return null
    }

    private fun stopSession(dataSessionId: String, why: String) {
        val stopped = synchronized(lock) {
            val gone = ArrayList<Stream>()
            for (stream in streams.values.toList()) {
                if (stream.key.dataSessionId == dataSessionId) retireLocked(stream, gone)
            }
            gone
        }
        for (stream in stopped) {
            finishStale(stream)
            DiagnosticLog.log(TAG, "[$attemptId] 关播放器：${stream.label()}，$why")
        }
    }

    private companion object {
        const val TAG = "OpenHC-Audio"

        /** 每一路每这么多包记一行统计（媒体 AAC 约 10 秒）。 */
        const val STATS_EVERY = 500L


        /** 控制连接上的声音这么久之内收到过，就算还在放。 */
        private const val CONTROL_AUDIO_ACTIVE_MS = 1_500L

        private const val RECOVERY_LOG_SPACING_MILLIS = 1_000L

        fun encodingOf(codec: AudioCodec): AudioPlayer.Encoding =
            if (codec == AudioCodec.PCM) AudioPlayer.Encoding.PCM_16 else AudioPlayer.Encoding.AAC

        fun usageOf(route: AudioRoute): AudioUsage = when (route) {
            AudioRoute.MEDIA -> AudioUsage.MEDIA
            AudioRoute.NAVIGATION -> AudioUsage.NAVIGATION
            AudioRoute.VOICE -> AudioUsage.ASSISTANT
            AudioRoute.CALL -> AudioUsage.CALL
            AudioRoute.RINGTONE -> AudioUsage.RINGTONE
        }
    }
}
