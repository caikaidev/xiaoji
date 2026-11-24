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

    @Test fun `同版本覆盖完成后不复用上次下载的 APK`() {
        var saved = ""
        fun state() = PendingApkInstall({ saved }, { saved = it })
        state().downloaded()
        assertTrue(state().canReuse(startedForInstalledAt = 100L, installedAt = 100L, apkModifiedAt = 200L))
        assertFalse(state().canReuse(startedForInstalledAt = 100L, installedAt = 300L, apkModifiedAt = 200L))
        assertFalse(state().pending)
    }

    @Test fun `安装时间变化才清理这次下载的 APK`() {
        assertFalse(belongsToPreviousInstallation(100L, 100L, 200L))
        assertTrue(belongsToPreviousInstallation(100L, 300L, 200L))
        assertFalse(belongsToPreviousInstallation(null, 100L, 200L))
        assertTrue(belongsToPreviousInstallation(null, 300L, 200L))
    }

    @Test fun `旧下载记录仍可续装但已覆盖的 APK 会过期`() {
        var saved = ""
        val state = PendingApkInstall({ saved }, { saved = it })
        state.downloaded()
        assertTrue(state.canReuse(startedForInstalledAt = null, installedAt = 100L, apkModifiedAt = 200L))
        assertFalse(state.canReuse(startedForInstalledAt = null, installedAt = 300L, apkModifiedAt = 200L))
        assertFalse(state.pending)
    }
}
