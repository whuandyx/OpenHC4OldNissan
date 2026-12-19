package io.github.gcbond.openhc.core.session

/** 可选的媒体线程入口。prepare/complete 仍只允许在协议线程调用。
 * process 可在单独的串行视频线程运行；调用方必须持有独占、不可再修改的数据。
 * 不允许通过此接口并发调用 SessionLogic.onData。
 */
interface VideoWorkSession {
    fun prepareVideoWork(id: Int, data: ByteArray, offset: Int, length: Int): VideoWork?
}

class VideoWork(
    val process: () -> Unit,
    val complete: (Exception?) -> List<SessionOutput>,
    /** Only when complete(null) drains all progress for this endpoint, independent of chunk. */
    val cumulativeProgress: Boolean = false,
)
