package com.fuji.foundation.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ApkDownloadProgressTest {
    @Test fun `总大小未知时不显示百分比`() {
        assertNull(ApkDownloadProgress(ApkDownloadPhase.DOWNLOADING, 1024L, -1L).position)
    }

    @Test fun `下载进度由实际字节计算且完成前不到百分之百`() {
        assertEquals(2570, ApkDownloadProgress(ApkDownloadPhase.DOWNLOADING, 257L, 1000L).position)
        assertEquals(9999, ApkDownloadProgress(ApkDownloadPhase.DOWNLOADING, 1000L, 1000L).position)
        assertEquals(10000, ApkDownloadProgress(ApkDownloadPhase.READY).position)
    }
}
