package io.github.gcbond.openhc.connection

import android.os.Process
import io.github.gcbond.openhc.core.session.SessionChannel

/** P350 保留系统显示线程的调度余量，仅音频读线程使用音频优先级。 */
internal object SessionThreadPriority {
    fun apply(channel: SessionChannel?) {
        Process.setThreadPriority(priorityFor(channel))
    }

    fun priorityFor(channel: SessionChannel?): Int = when (channel) {
        SessionChannel.AUDIO -> Process.THREAD_PRIORITY_AUDIO
        else -> Process.THREAD_PRIORITY_DISPLAY
    }
}
