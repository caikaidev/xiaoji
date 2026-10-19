package com.fuji.foundation.log

import timber.log.Timber

/**
 * 未捕获异常记录：先通过 Timber 输出到 Logcat / 文件并等待文件写完，再交给原有处理器（系统崩溃弹窗等）。
 */
internal object CrashLogger {

    @Volatile
    private var installed = false

    fun install(fileTree: FileLoggingTree?) {
        if (installed) return
        installed = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                Timber.e(throwable, "Uncaught exception in thread %s", thread.name)
                fileTree?.flush()
            }
            previous?.uncaughtException(thread, throwable)
        }
    }
}
