package com.fuji.xiaoji.camera

import com.fuji.foundation.foreground.ForegroundAppSnapshot

/** 只认本轮从小集切出的主屏任务；观察到用户离开后永久放弃此次恢复。 */
internal class BsdPreviewReturn(
    val originalTask: Int,
    private val originalPackage: String,
    private val previewPackage: String,
    startedAt: Long,
) {
    private var lastSampleAt = startedAt
    private var previewTask: Int? = null
    var cancelled = false
        private set

    fun observe(top: ForegroundAppSnapshot): Boolean {
        if (cancelled || top.displayId != 0 || top.sampledAtElapsedMs < lastSampleAt) return false
        lastSampleAt = top.sampledAtElapsedMs
        if (!top.isKnown || !top.hasExactTaskData) {
            if (top.error == "keyguard_locked" || top.error == "screen_not_interactive") cancelled = true
            return false
        }
        val taskId = top.taskId
        if (top.packageName == previewPackage && taskId != null && taskId >= 0) {
            if (previewTask != null && previewTask != taskId) cancelled = true
            previewTask = taskId
            return !cancelled
        }
        if (previewTask != null || top.packageName != originalPackage || top.taskId != originalTask) {
            cancelled = true
        }
        return false
    }
}
