package com.fuji.foundation

import android.app.Application
import android.util.Log
import com.fuji.foundation.log.CrashLogger
import com.fuji.foundation.log.FileLoggingTree
import com.fuji.foundation.update.UpdateConfig
import com.fuji.foundation.update.UpdateManager
import timber.log.Timber

/**
 * 基础能力库入口。宿主在 Application.onCreate 中调用一次 [init]。
 *
 * 各能力相互独立：
 *  - 前台常驻 Service / 保活：[com.fuji.foundation.service.KeepAlive]
 *  - 后台运行相关权限检查与引导：[com.fuji.foundation.permission.PermissionGuide]
 *  - 检查更新：[com.fuji.foundation.update.UpdateManager]
 *  - 日志（Logcat + 文件）：[FileLoggingTree]，当前实例见 [fileLogger]
 */
object Foundation {

    /** 更新配置；未配置时为 null，检查更新直接跳过。运行时可通过 [UpdateManager.configure] 替换。 */
    @Volatile
    var updateConfig: UpdateConfig? = null
        internal set

    /** 文件日志；未启用时为 null。可用于获取日志文件做上传 / 分享。 */
    @Volatile
    var fileLogger: FileLoggingTree? = null
        private set

    fun init(app: Application, config: FoundationConfig) {
        updateConfig = config.update
        if (config.logcat) {
            Timber.plant(Timber.DebugTree())
        }
        val fileTree = config.logFilePrefix?.let { prefix ->
            FileLoggingTree(app, prefix, config.logRetainDays, config.logFileMinPriority)
                .also { Timber.plant(it) }
        }
        fileLogger = fileTree
        if (config.logCrash) {
            CrashLogger.install(fileTree)
        }
        Timber.i(
            "Foundation initialized (debug=%s, logcat=%s, logFile=%s)",
            config.debug, config.logcat, fileTree?.logDir?.absolutePath,
        )
    }
}

data class FoundationConfig(
    /** 是否为调试包，一般传 BuildConfig.DEBUG。 */
    val debug: Boolean = false,
    /** 是否输出 Logcat 日志，默认跟随 [debug]；release 也需要时显式传 true。 */
    val logcat: Boolean = debug,
    /** 文件日志前缀（文件名形如 `xiaoji-2026-01-01.log`），null 表示不写文件日志。 */
    val logFilePrefix: String? = null,
    /** 文件日志保留天数（含今天），默认 3 天。 */
    val logRetainDays: Long = 3,
    /** 写入文件的最低日志级别（[Log.VERBOSE] ~ [Log.ASSERT]）。 */
    val logFileMinPriority: Int = Log.VERBOSE,
    /** 是否记录未捕获异常（崩溃前写入 Logcat / 文件）。 */
    val logCrash: Boolean = true,
    /** 检查更新配置，null 表示不启用。 */
    val update: UpdateConfig? = null,
)
