package io.github.gcbond.openhc.diagnostics

/** 诊断只保留状态与统计；系统快照在进入可导出目录前同样脱敏。 */
internal object DiagnosticText {
    private val mac = Regex("(?i)\\b(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\\b")
    private val ip = Regex("\\b(?:[0-9]{1,3}\\.){3}[0-9]{1,3}\\b")
    private val secret = Regex("(?i)(\\b(?:password|sessionKey|authKey|privateKey|pin)\\b|连接码|配对码)([\\s:=：\"]+)[A-Za-z0-9+/=_-]{4,}")
    private val hex = Regex("\\b[0-9a-fA-F]{32,}\\b")
    private val token = Regex("\\b[A-Za-z0-9+/]{64,}={0,2}")

    fun redact(value: String): String = token.replace(hex.replace(secret.replace(ip.replace(mac.replace(value, "<mac>"), "<ip>"), "$1$2<redacted>"), "<hex>"), "<token>")

    fun json(value: String): String = buildString {
        append('"')
        for (c in value) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }

    /** 现有日志的稳定字段转换为机器可读指标，原说明仍保留。 */
    fun fields(message: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        fun pick(name: String, pattern: String) { Regex(pattern).find(message)?.groupValues?.get(1)?.let { result[name] = it } }
        if (message.contains("USB 调度")) {
            pick("usb_queue_frames", "待处理 (\\d+) 帧")
            pick("usb_queue_max_ms", "排队最大 (\\d+)ms")
            pick("usb_work_max_ms", "单轮工作最大 (\\d+)ms")
            pick("usb_out_blocks", "待发 (\\d+) 块")
        }
        if (message.contains("音频 TCP 接收")) {
            pick("audio_tcp_bytes", "累计 (\\d+) 字节")
            pick("audio_tcp_idle_ms", "距上次数据 (-?\\d+)ms")
            pick("audio_tcp_reassembly_bytes", "重组缓存 (\\d+) 字节")
        }
        if (message.contains("已送进播放器")) {
            pick("audio_packets", "已送进播放器 (\\d+) 包")
            pick("audio_queue_ms", "队列 (\\d+)ms")
            pick("audio_written_pending_ms", "音轨已写未播 (\\d+)ms")
            pick("audio_input_fps", "接收(\\d+)帧/s")
            pick("audio_output_fps", "音轨消费(\\d+)帧/s")
            pick("audio_concealed_ms", "短断供补静音(\\d+)ms")
            pick("audio_overflow_ms", "突发超限丢 (\\d+)ms")
        }
        for (m in Regex("\\b([A-Za-z][A-Za-z0-9_]{0,39})=(-?\\d+(?:\\.\\d+)?)").findAll(message)) {
            val numeric = m.groupValues[2].toLongOrNull()?.toString()
                ?: m.groupValues[2].toDoubleOrNull()?.takeIf { it.isFinite() }?.toString()
            if (result.size < 32 && numeric != null) result[m.groupValues[1]] = numeric
        }
        return result
    }
}
