package com.fuji.xiaoji.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryPromptPolicyTest {
    @Test fun blockedRecoveryShowsOnceAfterUnlock() {
        assertFalse(RecoveryPromptPolicy.shouldShow(true, true, true, false, false))
        assertTrue(RecoveryPromptPolicy.shouldShow(true, true, false, false, false))
        assertFalse(RecoveryPromptPolicy.shouldShow(true, true, false, true, true))
        // 稍后关闭后，进程重建仍从持久化的启动次数判断，不重复打扰。
        assertFalse(RecoveryPromptPolicy.shouldShow(true, true, false, false, true))
        assertTrue(RecoveryPromptPolicy.shouldShow(true, true, false, false, false))
    }

    @Test fun permissionDeniedOrRecoveredNeverShowsOverlay() {
        assertFalse(RecoveryPromptPolicy.shouldShow(true, false, false, false, false))
        assertFalse(RecoveryPromptPolicy.shouldShow(false, true, false, false, false))
    }
}
