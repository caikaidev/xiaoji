package com.fuji.foundation.update

/** 与下载任务分离的安装状态；授权返回和进程恢复都不能丢失已经下载的 APK。 */
internal class PendingApkInstall(private val read: () -> String, private val write: (String) -> Unit) {
    val pending: Boolean get() = read().isNotEmpty()
    val isWaitingForPermission: Boolean get() = read() == "permission"
    fun downloaded() = write("ready")
    fun waitingForPermission() = write("permission")
    fun clear() = write("")

    /** 设备完成覆盖安装后，之前的下载不再复用。旧记录用文件时间兼容。 */
    fun canReuse(startedForInstalledAt: Long?, installedAt: Long, apkModifiedAt: Long): Boolean {
        if (!pending) return false
        val sameInstallation = startedForInstalledAt?.let { it == installedAt } ?: (apkModifiedAt > installedAt)
        if (apkModifiedAt > 0L && sameInstallation) return true
        clear()
        return false
    }
    fun resumeAfterPermission(allowed: Boolean): Boolean {
        if (!isWaitingForPermission || !allowed) return false
        write("ready")
        return true
    }
}
