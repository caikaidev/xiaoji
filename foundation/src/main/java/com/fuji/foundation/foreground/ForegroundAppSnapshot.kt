package com.fuji.foundation.foreground

/** 一次采样的前台组件；查询失败时组件为空，不能沿用上次前台参与业务判断。 */
data class ForegroundAppSnapshot(
    val packageName: String?,
    val activityName: String?,
    val displayId: Int?,
    val sampledAtElapsedMs: Long,
    val source: String,
    val error: String? = null,
    val hasExactTaskData: Boolean = false,
    val taskId: Int? = null,
    val observedAtWallTimeMs: Long? = null,
) {
    val isKnown: Boolean
        get() = !packageName.isNullOrBlank() && !activityName.isNullOrBlank() && error == null
}

/** 将 Android 对象转换为纯数据后再选择，避免把副屏或后台任务当作主屏前台。 */
internal data class ForegroundTask(
    val packageName: String,
    val activityName: String,
    val displayId: Int,
    val taskId: Int?,
    val visible: Boolean,
    val focused: Boolean,
)

internal fun selectForegroundTask(tasks: List<ForegroundTask>, displayId: Int): ForegroundTask? =
    tasks.filter {
        it.displayId == displayId && it.visible && it.focused &&
            it.packageName.isNotBlank() && it.activityName.isNotBlank()
    }.distinctBy { Triple(it.taskId, it.packageName, it.activityName) }.singleOrNull()

/** 使用记录只是普通手机的测试降级，不把多窗口的多个 resumed Activity 伪装成唯一焦点。 */
internal class UsageForegroundTracker {
    data class Activity(val packageName: String, val className: String, val resumedAt: Long)

    private val resumed = linkedMapOf<Pair<String, String>, Activity>()

    fun onResumed(packageName: String?, className: String?, timestamp: Long) {
        if (packageName.isNullOrBlank() || className.isNullOrBlank()) return
        resumed[packageName to className] = Activity(packageName, className, timestamp)
    }

    fun onPausedOrStopped(packageName: String?, className: String?) {
        if (packageName == null) return
        // 某些 ROM 不提供类名，不能把该包中的旧记录继续当作有效前台。
        if (className.isNullOrBlank()) resumed.keys.removeAll { it.first == packageName }
        else resumed.remove(packageName to className)
    }

    fun clear() = resumed.clear()

    fun current(): Activity? = resumed.values.singleOrNull()
}
