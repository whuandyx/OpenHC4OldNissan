package io.github.gcbond.openhc.diagnostics

/** Immutable display snapshot. Read age is not MCU source freshness or a calibrated speed. */
internal data class VehicleSpeedReading(val raw: String?, val status: String, val readAtMs: Long) {
    fun display(nowMs: Long): String {
        val age = (nowMs - readAtMs).coerceAtLeast(0)
        val stale = nowMs < readAtMs || readAtMs < 0 || age > 3_000
        val valid = raw?.toIntOrNull() in 0..250
        val value = if (!stale && status == "ok" && valid) raw else "不可用"
        val state = if (stale) "数据已过期，请重新开始读取" else when (if (status == "ok" && !valid) "error" else status) {
            "ok" -> "读取成功"
            "permission_denied" -> "读取被拒绝"
            "missing_service" -> "车辆服务不存在"
            "sdk_unavailable" -> "车辆接口不可用"
            else -> "读取失败（$status）"
        }
        return "车速原始值：$value\n\n$state · 读取距今 ${age / 1_000} 秒\n\n原始值，非已确认 km/h\n车辆源更新时间未知，360 判断默认放行。"
    }

    companion object {
        fun from(values: Map<String, String>, readAtMs: Long) = VehicleSpeedReading(
            values["speed_raw"]?.takeIf { values["speed_status"] == "ok" && it.toIntOrNull() != null },
            values["speed_status"] ?: "error", readAtMs,
        )
    }
}
