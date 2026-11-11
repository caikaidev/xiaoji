package com.fuji.foundation.update

import org.junit.Assert.*
import org.junit.Test

class PendingApkInstallTest {
    @Test fun `下载完成到授权返回跨实例恢复且安装取消可以重试`() {
        var saved = ""
        fun state() = PendingApkInstall({ saved }, { saved = it })
        state().downloaded()
        assertTrue(state().pending)
        state().waitingForPermission()
        assertFalse(state().resumeAfterPermission(false))
        assertTrue(state().resumeAfterPermission(true))
        assertFalse(state().resumeAfterPermission(true))
        assertTrue(state().pending)
        state().clear()
        assertFalse(state().pending)
    }
}
