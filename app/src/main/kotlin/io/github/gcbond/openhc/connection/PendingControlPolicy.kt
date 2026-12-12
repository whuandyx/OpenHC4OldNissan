package io.github.gcbond.openhc.connection

/** 只有同一次系统启动内的进程重启才允许接管未完成的 USB 控制端口。 */
internal object PendingControlPolicy {
    fun canResume(port: Int, savedBoot: String?, currentBoot: String?): Boolean =
        port in 1..65535 && !currentBoot.isNullOrBlank() && savedBoot == currentBoot
}

/** 缓存到进程内，避免每次读设置都访问 proc；取不到时不接管旧连接。 */
internal object CurrentBootIdentity {
    val value: String? by lazy {
        try {
            java.io.File("/proc/sys/kernel/random/boot_id").readText(Charsets.US_ASCII).trim()
                .takeIf { it.matches(Regex("[0-9a-fA-F-]{36}")) }
        } catch (_: Exception) { null }
    }
}
