package com.fuji.foundation.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionInitializationTest {
    @Test fun ordinaryPhoneNeverReadsManagementFlagsOrCallsGrantApis() {
        val store = MemoryStore()
        val result = PermissionInitializationRunner(store).run(listOf(
            PermissionInitializationAction("microphone", false, { false },
                apply = { error("普通手机不能调用授权接口") },
                hasUserOrPolicyDecision = { error("普通手机不能查询隐藏权限标志") }),
        )).single()
        assertEquals(PermissionInitializationStatus.MANUAL_REQUIRED, result.status)
        assertTrue(store.handled.isEmpty())
    }

    @Test fun firstGrantIsReadBackButLaterUserRevocationIsNotOverwritten() {
        val store = MemoryStore()
        var granted = false
        var grants = 0
        val action = PermissionInitializationAction("microphone", true, { granted }, {
            grants++
            granted = true
        })
        assertEquals(PermissionInitializationStatus.GRANTED,
            PermissionInitializationRunner(store).run(listOf(action)).single().status)
        granted = false
        val nextLaunch = PermissionInitializationRunner(store).run(listOf(action)).single()
        assertEquals(PermissionInitializationStatus.PREVIOUSLY_HANDLED, nextLaunch.status)
        assertEquals(false, nextLaunch.granted)
        assertEquals(1, grants)
    }

    @Test fun existingAuthorizationIsRememberedBeforeLaterRevocation() {
        val store = MemoryStore()
        var granted = true
        val action = PermissionInitializationAction("overlay", true, { granted }, {
            error("已有授权后被撤销，不能强行重新开启")
        })
        PermissionInitializationRunner(store).run(listOf(action))
        granted = false
        assertEquals(PermissionInitializationStatus.PREVIOUSLY_HANDLED,
            PermissionInitializationRunner(store).run(listOf(action)).single().status)
    }

    @Test fun systemCallReturningNormallyIsNotMistakenForPermissionSuccess() {
        val result = PermissionInitializationRunner(MemoryStore()).run(listOf(
            PermissionInitializationAction("call_log", true, { false }, { }),
        )).single()
        assertEquals(PermissionInitializationStatus.FAILED, result.status)
        assertEquals(false, result.granted)
    }

    @Test fun unavailableRomApiDoesNotPreventOtherIndependentPermissions() {
        var cameraGranted = false
        val results = PermissionInitializationRunner(MemoryStore()).run(listOf(
            PermissionInitializationAction("overlay", true, { false }, {
                throw NoSuchMethodException("厂商未提供此接口")
            }),
            PermissionInitializationAction("camera", true, { cameraGranted }, { cameraGranted = true }),
        ))
        assertEquals(PermissionInitializationStatus.FAILED, results[0].status)
        assertEquals(PermissionInitializationStatus.GRANTED, results[1].status)
        assertTrue(cameraGranted)
    }

    @Test fun userAndPolicyDecisionsArePreserved() {
        val result = PermissionInitializationRunner(MemoryStore()).run(listOf(
            PermissionInitializationAction("camera", true, { false },
                apply = { error("不能覆盖用户或策略决定") },
                hasUserOrPolicyDecision = { true }),
        )).single()
        assertEquals(PermissionInitializationStatus.USER_OR_POLICY_CONTROLLED, result.status)
    }

    @Test fun failedPersistencePreventsRepeatedUntrackedMutations() {
        var applied = false
        val store = object : PermissionInitializationStore {
            override fun wasHandled(id: String) = false
            override fun markHandled(id: String) = false
        }
        val result = PermissionInitializationRunner(store).run(listOf(
            PermissionInitializationAction("battery", true, { false }, { applied = true }),
        )).single()
        assertEquals(PermissionInitializationStatus.FAILED, result.status)
        assertFalse(applied)
    }

    private class MemoryStore : PermissionInitializationStore {
        val handled = mutableSetOf<String>()
        override fun wasHandled(id: String) = id in handled
        override fun markHandled(id: String): Boolean { handled.add(id); return true }
    }
}
