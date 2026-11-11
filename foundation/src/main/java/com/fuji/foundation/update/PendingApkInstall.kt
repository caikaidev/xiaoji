package com.fuji.foundation.update

/** 与下载任务分离的安装状态；授权返回和进程恢复都不能丢失已经下载的 APK。 */
internal class PendingApkInstall(private val read: () -> String, private val write: (String) -> Unit) {
    val pending: Boolean get() = read().isNotEmpty()
    fun downloaded() = write("ready")
    fun waitingForPermission() = write("permission")
    fun clear() = write("")
    fun resumeAfterPermission(allowed: Boolean): Boolean {
        if (read() != "permission" || !allowed) return false
        write("ready")
        return true
    }
}
