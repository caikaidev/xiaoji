package com.fuji.xiaoji.audio

import android.content.Context
import com.fuji.foundation.audio.SystemVolumeMaximizeReport
import com.fuji.foundation.audio.SystemVolumeMaximizer
import com.fuji.xiaoji.BuildConfig
import timber.log.Timber

/**
 * 车机端启动后将系统所有音量流调至最大；司机端通过 [BuildConfig.MAX_SYSTEM_VOLUME_ON_STARTUP] 关闭，不触碰系统音量。
 */
object StartupVolumePolicy {
    fun applyOnStartup(context: Context): SystemVolumeMaximizeReport? =
        applyIfEnabled(BuildConfig.MAX_SYSTEM_VOLUME_ON_STARTUP) {
            SystemVolumeMaximizer.maximizeAll(context)
        }

    internal fun applyIfEnabled(
        enabled: Boolean = BuildConfig.MAX_SYSTEM_VOLUME_ON_STARTUP,
        maximize: () -> SystemVolumeMaximizeReport,
    ): SystemVolumeMaximizeReport? {
        if (!enabled) {
            Timber.tag("SystemVolume").i("启动音量最大化已关闭（flavor=%s）", BuildConfig.FLAVOR)
            return null
        }
        return runCatching(maximize).onFailure { error ->
            Timber.tag("SystemVolume").w(error, "启动音量最大化失败，不阻断应用启动")
        }.getOrNull()
    }
}
