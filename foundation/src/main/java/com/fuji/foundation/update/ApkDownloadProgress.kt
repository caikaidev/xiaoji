package com.fuji.foundation.update

internal data class ApkDownloadProgress(val bytes: Long = 0L, val totalBytes: Long = -1L) {
    val position: Int?
        get() {
            if (totalBytes <= 0L) return null
            // 系统确认下载完成前，百分比最多显示 99%。
            return (bytes.coerceAtLeast(0L).toDouble() / totalBytes * SCALE).toInt().coerceIn(0, SCALE - 1)
        }

    companion object {
        const val SCALE = 10_000
    }
}
