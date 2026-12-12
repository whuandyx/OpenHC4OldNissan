package io.github.gcbond.openhc.connection

/** USB 就绪回调与控制器收尾的交接点。创建、发布、启动和关闭启动闸门互斥。
 * stop 返回之前已启动的唯一执行器；真正的阻塞 close 在锁外做。
 */
internal class UsbRunnerLifecycle<T : Any> {
    private var stopping = false
    private var runner: T? = null

    @Synchronized
    fun start(eligible: () -> Boolean, create: () -> T, launch: (T) -> Unit): Boolean {
        if (stopping || runner != null || !eligible()) return false
        val value = create()
        runner = value // launch 部分失败时也保留对象，让 stop 能收回资源。
        launch(value)
        return true
    }

    @Synchronized
    fun stop(markStopping: () -> Unit): T? {
        stopping = true
        markStopping()
        return runner
    }
}
