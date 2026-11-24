package com.fuji.foundation.update

import org.junit.Assert.assertEquals
import org.junit.Test

class ApkDownloadProgressTest {
    @Test fun `总大小未知时按 16 MiB 估算`() {
        assertEquals(0, ApkDownloadProgress().position)
        assertEquals(5000, ApkDownloadProgress(8L * 1024 * 1024, -1L).position)
    }

    @Test fun `未知大小的估算进度停在百分之九十五`() {
        assertEquals(9500, ApkDownloadProgress(16L * 1024 * 1024, -1L).position)
        assertEquals(9500, ApkDownloadProgress(32L * 1024 * 1024, 0L).position)
    }

    @Test fun `按照实际字节计算进度且等待系统结束`() {
        assertEquals(2570, ApkDownloadProgress(257L, 1000L).position)
        assertEquals(9999, ApkDownloadProgress(1000L, 1000L).position)
    }
}
