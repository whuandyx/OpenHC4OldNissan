package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit

/**
 * 有线连接的有限异常恢复设置（单独一个 SharedPreferences 文件）。
 *
 * 恢复默认关闭：有线链路切换和 USB 授权都可能需要用户参与，默认自动再试容易把真实问题
 * 藏起来。打开后仍受 [MAX_RETRIES] 限制，具体的 2/5/10 秒退避由连接层策略固定控制。
 * 任意线程可读写。
 */
class RecoveryPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 临时有线故障是否允许有限自动恢复；默认关闭。 */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    /** 一次用户要求连接期间最多自动重试多少次；始终限制在 0..3。默认 3。 */
    var maxRetries: Int
        get() = prefs.getInt(KEY_MAX_RETRIES, DEFAULT_MAX_RETRIES).coerceIn(0, MAX_RETRIES)
        set(value) = prefs.edit { putInt(KEY_MAX_RETRIES, value.coerceIn(0, MAX_RETRIES)) }

    companion object {
        const val DEFAULT_MAX_RETRIES = 3
        const val MAX_RETRIES = 3

        private const val FILE = "openhc-wired-recovery"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_MAX_RETRIES = "max_retries"
    }
}
