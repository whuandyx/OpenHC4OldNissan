package io.github.gcbond.openhc.demo

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import io.github.gcbond.openhc.input.NissanSteeringBridge
import io.github.gcbond.openhc.platform.compat.DiagLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 仅调试包：在实际应用 UID 下反复启动／取消监听，复现旧 ROM 的并发 close/read 崩溃。 */
class NissanKeysStressActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cancelled = false
    @Volatile private var bridge: NissanSteeringBridge? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(TextView(this).apply { text = "方向盘监听启停诊断中，不需要连接手机。"; textSize = 20f })
        val rounds = intent.getIntExtra("rounds", 18).coerceIn(6, 36)
        Thread({
            var readyCount = 0
            var completed = 0
            try {
                val delays = longArrayOf(0, 50, 350, 1800, 2600, 3200)
                repeat(rounds) { round ->
                    if (cancelled) throw IllegalStateException("activity cancelled")
                    val started = CountDownLatch(1)
                    main.post { bridge = NissanSteeringBridge.start(applicationContext) { _, _ -> }; started.countDown() }
                    check(started.await(5, TimeUnit.SECONDS)) { "start did not run" }
                    val current = checkNotNull(bridge) { "unsupported head unit" }
                    Thread.sleep(delays[round % delays.size])
                    if (current.isReady) readyCount++
                    val stopped = CountDownLatch(1)
                    main.post { current.close(); current.close(); stopped.countDown() }
                    check(stopped.await(5, TimeUnit.SECONDS)) { "stop did not run" }
                    check(current.awaitStopped(5000)) { "listener thread did not exit" }
                    completed++
                    DiagLog.i(TAG, "ROUND $completed/$rounds ready=$readyCount stopped=true")
                }
                check(readyCount >= 2) { "too few accepted socket cases: $readyCount" }
                DiagLog.i(TAG, "PASS rounds=$completed ready=$readyCount noConcurrentSocketClose=true")
            } catch (error: Exception) {
                DiagLog.e(TAG, "FAIL rounds=$completed ready=$readyCount ${error.javaClass.simpleName}: ${error.message}")
            } finally {
                bridge?.close()
                main.post { if (!isFinishing) finish() }
            }
        }, "NissanKeyStress").apply { isDaemon = true; start() }
    }

    override fun onDestroy() {
        cancelled = true
        bridge?.close()
        super.onDestroy()
    }

    companion object { private const val TAG = "OpenHC-KeyStress" }
}
