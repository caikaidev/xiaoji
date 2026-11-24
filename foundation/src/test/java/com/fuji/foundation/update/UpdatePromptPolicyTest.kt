package com.fuji.foundation.update

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdatePromptPolicyTest {
    private val cached = UpdateResult.UpdateAvailable(
        UpdateInfo(versionCode = 10, versionName = "0.10.0", url = "https://example.com/old.apk"),
        force = true,
    )

    @Test fun `有缓存仍检查并展示后端的新版本和下载地址`() = runTest {
        val latest = UpdateResult.UpdateAvailable(
            UpdateInfo(versionCode = 11, versionName = "0.1.1", url = "https://example.com/new.apk"),
            force = true,
        )
        assertEquals(latest, resolveUpdatePrompt(cached) { latest })
    }

    @Test fun `后端撤回更新时不恢复旧弹窗`() = runTest {
        val latest = UpdateResult.NoUpdate("暂无可用升级")
        assertEquals(latest, resolveUpdatePrompt(cached) { latest })
    }

    @Test fun `检查失败时回退到有效缓存`() = runTest {
        val error = UpdateResult.Error("网络不可用")
        assertEquals(cached, resolveUpdatePrompt(cached) { error })
        assertEquals(error, resolveUpdatePrompt(null) { error })
    }
}
