package com.fuji.foundation.update

/** 自动升级的当前阶段；未知总大小不显示估算百分比。 */
sealed interface AutomaticUpdateProgress {
    data object Idle : AutomaticUpdateProgress
    data class Downloading(val percent: Int?, val paused: Boolean = false) : AutomaticUpdateProgress
    data object Verifying : AutomaticUpdateProgress
    data object Ready : AutomaticUpdateProgress
    data object DownloadFailed : AutomaticUpdateProgress
    data object Installing : AutomaticUpdateProgress

    companion object {
        internal fun from(
            progress: ApkDownloadProgress?, installing: Boolean,
            verifying: Boolean = false, ready: Boolean = false, downloadFailed: Boolean = false,
        ): AutomaticUpdateProgress =
            when {
                installing -> Installing
                verifying -> Verifying
                ready -> Ready
                progress == null && downloadFailed -> DownloadFailed
                progress == null -> Idle
                progress.bytes < 0 || progress.totalBytes <= 0 -> Downloading(null, progress.paused)
                else -> Downloading(progress.position / (ApkDownloadProgress.SCALE / 100), progress.paused)
            }
    }
}
