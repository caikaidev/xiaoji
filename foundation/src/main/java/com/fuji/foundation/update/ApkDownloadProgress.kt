package com.fuji.foundation.update

internal data class ApkDownloadProgress(
    val bytes: Long = -1L, val totalBytes: Long = -1L, val paused: Boolean = false,
) {
    val position: Int
        get() {
            val hasTotalSize = totalBytes > 0L
            val size = if (hasTotalSize) totalBytes else ESTIMATED_APK_BYTES
            // 未知大小时估算到 95% 即停，下载完成由系统判定。
            val maxPosition = if (hasTotalSize) SCALE - 1 else 95 * SCALE / 100
            return (bytes.coerceAtLeast(0L).toDouble() / size * SCALE).toInt().coerceIn(0, maxPosition)
        }

    companion object {
        const val SCALE = 10_000
        private const val ESTIMATED_APK_BYTES = 16L * 1024 * 1024
    }
}
