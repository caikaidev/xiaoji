package com.fuji.foundation.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ApkDownloadProgressTest {
    @Test fun `总大小未知时使用不定进度`() {
        assertNull(ApkDownloadProgress(1024L, -1L).position)
    }

    @Test fun `按照实际字节计算进度且等待系统结束`() {
        assertEquals(2570, ApkDownloadProgress(257L, 1000L).position)
        assertEquals(9999, ApkDownloadProgress(1000L, 1000L).position)
    }
}
