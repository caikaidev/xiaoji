package com.fuji.foundation.update

/** 与下载任务分离的安装状态；授权返回和进程恢复都不能丢失已经下载的 APK。 */
internal class PendingApkInstall(private val read: () -> String, private val write: (String) -> Unit) {
    val pending: Boolean get() = read().isNotEmpty()
    fun downloaded() = write("ready")
    fun waitingForPermission() = write("permission")
    fun clear() = write("")

    /** 设备完成覆盖安装后，之前的下载不再复用。旧记录用文件时间兼容。 */
    fun canReuse(startedForInstalledAt: Long?, installedAt: Long, apkModifiedAt: Long): Boolean {
        if (!pending) return false
        if (apkModifiedAt > 0L && !belongsToPreviousInstallation(startedForInstalledAt, installedAt, apkModifiedAt)) {
            return true
        }
        clear()
        return false
    }
    fun resumeAfterPermission(allowed: Boolean): Boolean {
        if (read() != "permission" || !allowed) return false
        write("ready")
        return true
    }
}

/** 安装时间变化也涵盖相同版本号的重新安装。旧记录按文件与安装时间判定。 */
internal fun belongsToPreviousInstallation(
    startedForInstalledAt: Long?,
    installedAt: Long,
    apkModifiedAt: Long,
): Boolean = startedForInstalledAt?.let { it != installedAt } ?: (apkModifiedAt in 1L..installedAt)
