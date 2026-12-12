package io.github.gcbond.openhc.demo

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.widget.TextView
import io.github.gcbond.openhc.platform.compat.DiagLog
import io.github.gcbond.openhc.platform.media.AudioPlayer
import io.github.gcbond.openhc.platform.media.AudioPlaybackMode
import io.github.gcbond.openhc.platform.media.AudioUsage
import java.util.concurrent.atomic.AtomicInteger

/** 静音真机自检：正常供数中插入 300ms 断供再补送，验证短断供不反复重启音轨。 */
class AudioContinuityCheckActivity : Activity() {
    @Volatile private var cancelled = false
    @Volatile private var player: AudioPlayer? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(TextView(this).apply { text = "音频连续输出静音自检中"; textSize = 22f })
        Thread({
            val failures = AtomicInteger()
            val starts = AtomicInteger()
            val resumes = AtomicInteger()
            var current: AudioPlayer? = null
            try {
                val output = AudioPlayer(AudioPlayer.Format(48000, 2, AudioPlayer.Encoding.PCM_16),
                    AudioPlayer.Listener { event ->
                        if (event is AudioPlayer.Event.Failed) failures.incrementAndGet()
                        if (event is AudioPlayer.Event.Started) starts.incrementAndGet()
                        if (event is AudioPlayer.Event.Resumed) resumes.incrementAndGet()
                        DiagLog.i(TAG, event.toString())
                    }, AudioPlaybackMode.STABLE.tuning(), AudioUsage.NAVIGATION)
                current = output
                player = output
                output.setVolume(0f)
                val chunk = ByteArray(480 * 4)
                val start = SystemClock.elapsedRealtime()
                var withheld = 0
                repeat(1600) { tick ->
                    check(!cancelled) { "cancelled" }
                    val wait = start + tick * 10L - SystemClock.elapsedRealtime()
                    if (wait > 0) Thread.sleep(wait)
                    if (tick % 400 in 150..179) withheld++ else {
                        repeat(withheld + 1) { output.queuePcm(chunk, 0, chunk.size, false) }
                        withheld = 0
                    }
                }
                check(failures.get() == 0 && starts.get() == 1 && resumes.get() == 0 && output.starvations == 0) {
                    "failures=${failures.get()} starts=${starts.get()} resumes=${resumes.get()} starvations=${output.starvations}"
                }
                check(output.droppedMillis == 0L) { "unexpected overflow=${output.droppedMillis}ms" }
                DiagLog.i(TAG, "PASS shortGaps=4 gapMillis=300 starts=1 resumes=0 starvations=0 ${output.clockDiagnostic}")
                Thread.sleep(1000) // 长断流应正常停声。
                check(output.starvations == 1) { "long idle did not stop once" }
                DiagLog.i(TAG, "PASS longIdleStopsOnce=true")
                repeat(30) { output.queuePcm(chunk, 0, chunk.size, false); Thread.sleep(10) }
                Thread.sleep(100)
                check(resumes.get() == 1 && failures.get() == 0) { "long idle resume failed" }
                DiagLog.i(TAG, "PASS longIdleResumesOnce=true ${output.clockDiagnostic}")
            } catch (error: Exception) {
                DiagLog.e(TAG, "FAIL ${error.javaClass.simpleName}: ${error.message}")
            } finally {
                current?.close()
                DiagLog.i(TAG, "released=${current?.awaitReleased(5000)}")
                runOnUiThread { finish() }
            }
        }, "AudioContinuityCheck").apply { isDaemon = true; start() }
    }

    override fun onDestroy() { cancelled = true; player?.close(); super.onDestroy() }
    companion object { private const val TAG = "OpenHC-AudioCheck" }
}
