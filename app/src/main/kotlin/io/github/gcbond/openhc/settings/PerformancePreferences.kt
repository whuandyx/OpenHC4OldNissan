package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit

class PerformancePreferences(context: Context) {
    private val prefs = context.getSharedPreferences("openhc-performance", Context.MODE_PRIVATE)
    var projectionButton: Boolean
        get() = prefs.getBoolean("projection_button", false)
        set(value) = prefs.edit { putBoolean("projection_button", value) }
}
