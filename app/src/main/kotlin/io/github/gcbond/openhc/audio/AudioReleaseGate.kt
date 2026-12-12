package io.github.gcbond.openhc.audio

import java.util.IdentityHashMap

/** 旧 owner 的 native 资源释放交接；调用方负责用自己的锁串行访问这些方法。 */
internal enum class AudioReleaseGateDecision {
    READY,
    WAIT,
}

/**
 * 记录仍由旧 owner 持有的资源。注册和状态检查都不等待；[requestClose] 只发停止请求，
 * 资源何时真正释放由 [isReleased] 决定。用 identity 记录 close 请求，避免旧完成通知误清理新 owner。
 */
internal class AudioReleaseGate<K, T>(
    requestClose: (T) -> Unit,
    private val isReleased: (T) -> Boolean,
) {
    private val closeRequest = requestClose
    private val pending = LinkedHashMap<K, T>()
    private val closeRequested = IdentityHashMap<T, Boolean>()

    /** 在旧对象从活动表移除时登记；不会调用 close，也不会等待。 */
    fun register(key: K, resource: T): Boolean {
        val current = pending[key]
        if (current != null && current !== resource) {
            if (!isReleased(current)) return false
            pending.remove(key)
            closeRequested.remove(current)
        }
        pending[key] = resource
        return true
    }

    /** 出锁后调用一次；只发 close 请求，不等待 owner thread。 */
    fun requestClose(key: K, resource: T): Boolean {
        if (pending[key] !== resource) return false
        if (closeRequested.put(resource, true) == null) closeRequest(resource)
        return true
    }

    /** 新 owner 建立前调用；旧资源未释放时返回 WAIT，已释放时清理并返回 READY。 */
    fun beforeCreate(key: K): AudioReleaseGateDecision {
        val resource = pending[key] ?: return AudioReleaseGateDecision.READY
        if (!isReleased(resource)) return AudioReleaseGateDecision.WAIT
        pending.remove(key)
        closeRequested.remove(resource)
        return AudioReleaseGateDecision.READY
    }

    /** 连接关闭时清理表；不等待、也不替调用方发 close。 */
    fun clear() {
        pending.clear()
        closeRequested.clear()
    }

    /** 仅供纯策略测试观察有限表是否已清理。 */
    internal fun pendingCount(): Int = pending.size
}
