package com.fuji.foundation.update

/** 自动升级的当前阶段；未知总大小不显示估算百分比。 */
sealed interface AutomaticUpdateProgress {
    data object Idle : AutomaticUpdateProgress
    data class Downloading(val percent: Int?) : AutomaticUpdateProgress
    data object Installing : AutomaticUpdateProgress

    companion object {
        internal fun from(progress: ApkDownloadProgress?, installing: Boolean): AutomaticUpdateProgress =
            when {
                installing -> Installing
                progress == null -> Idle
                progress.bytes < 0 || progress.totalBytes <= 0 -> Downloading(null)
                else -> Downloading(progress.position / (ApkDownloadProgress.SCALE / 100))
            }
    }
}
