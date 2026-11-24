package com.fuji.foundation.update

import androidx.annotation.StringRes

internal enum class ApkDownloadPhase {
    IDLE, QUEUED, DOWNLOADING, PAUSED, OTHER_DOWNLOAD, FAILED, READY, WAITING_PERMISSION, INSTALL_FAILED,
}

internal data class ApkDownloadProgress(
    val phase: ApkDownloadPhase,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = -1L,
    @StringRes val failureMessage: Int? = null,
) {
    val position: Int?
        get() {
            if (phase == ApkDownloadPhase.READY || phase == ApkDownloadPhase.WAITING_PERMISSION ||
                phase == ApkDownloadPhase.INSTALL_FAILED) return SCALE
            if (totalBytes <= 0L) return null
            // 系统确认下载成功前，进度最多显示 99%。
            return (bytesDownloaded.coerceAtLeast(0L).toDouble() / totalBytes * SCALE)
                .toInt().coerceIn(0, SCALE - 1)
        }

    val isBusy: Boolean
        get() = phase in setOf(
            ApkDownloadPhase.QUEUED, ApkDownloadPhase.DOWNLOADING, ApkDownloadPhase.PAUSED,
            ApkDownloadPhase.OTHER_DOWNLOAD,
        )

    companion object {
        const val SCALE = 10_000
    }
}
