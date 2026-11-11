package com.fuji.foundation.update

/** 下载任务的持久化状态；系统状态查询由 Android 层注入，便于 JVM 验证进程恢复。 */
internal class ApkDownloadTracker(
    private val readId: () -> Long,
    private val writeId: (Long) -> Unit,
    private val isActive: (Long) -> Boolean,
) {
    fun started(id: Long) = writeId(id)

    fun finished(id: Long) {
        if (readId() == id) writeId(-1)
    }

    fun isDownloading(): Boolean {
        val id = readId()
        if (id < 0) return false
        // 前台查询可能早于完成广播，不能提前清除用于匹配广播的任务号。
        return isActive(id)
    }
}
