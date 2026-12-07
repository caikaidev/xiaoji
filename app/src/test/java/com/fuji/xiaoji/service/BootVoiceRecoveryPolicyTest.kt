package com.fuji.xiaoji.service

import com.fuji.xiaoji.service.BootVoiceRecoveryPolicy.Action
import com.fuji.xiaoji.service.BootVoiceRecoveryPolicy.Phase
import com.fuji.xiaoji.service.BootVoiceRecoveryPolicy.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BootVoiceRecoveryPolicyTest {
    @Test fun unlockedBootClaimsOneAttemptBeforeOpeningHome() {
        val policy = bootPolicy()

        assertEquals(BOOT_COUNT, policy.pendingBoot)
        assertEquals(-1, policy.attemptedBoot)
        assertEquals(Action.OPEN_HOME, policy.next(snapshot()))

        // 调用方拿到 OPEN_HOME 时，已能先持久化认领记录，再执行页面启动。
        assertEquals(BOOT_COUNT, policy.attemptedBoot)
        assertEquals(Phase.OPENING_HOME, policy.phase)
        assertEquals(6_000L, policy.deadlineMillis)
        assertTrue(policy.monitoring)
    }

    @Test fun repeatedServiceAndStateCallbacksDoNotOpenHomeAgain() {
        val policy = bootPolicy()
        assertEquals(Action.OPEN_HOME, policy.next(snapshot()))

        policy.onServiceStarted(fromBoot = true)
        assertEquals(Action.WAIT, policy.next(snapshot(nowMillis = 1_100L)))
        policy.onServiceStarted(fromBoot = false)
        assertEquals(Action.WAIT, policy.next(snapshot(nowMillis = 2_000L)))

        assertEquals(BOOT_COUNT, policy.attemptedBoot)
        assertEquals(6_000L, policy.deadlineMillis)
    }

    @Test fun lockedBootWaitsWithoutConsumingAttemptOrStartingTimeout() {
        val policy = bootPolicy()

        assertEquals(Action.WAIT, policy.next(snapshot(locked = true)))
        policy.onServiceStarted(fromBoot = true)
        assertEquals(Action.WAIT, policy.next(snapshot(nowMillis = 30_000L, locked = true)))
        assertEquals(-1, policy.attemptedBoot)
        assertNull(policy.deadlineMillis)

        assertEquals(Action.OPEN_HOME, policy.next(snapshot(nowMillis = 30_100L)))
        assertEquals(BOOT_COUNT, policy.attemptedBoot)
        assertEquals(35_100L, policy.deadlineMillis)
    }

    @Test fun screenOffWaitsEvenWhenKeyguardIsNotLocked() {
        val policy = bootPolicy()

        assertEquals(Action.WAIT, policy.next(snapshot(interactive = false, locked = false)))
        assertEquals(-1, policy.attemptedBoot)
        assertNull(policy.deadlineMillis)

        assertEquals(Action.OPEN_HOME, policy.next(snapshot(nowMillis = 2_000L)))
    }

    @Test fun pendingUnlockSurvivesProcessRecreation() {
        val original = bootPolicy()
        assertEquals(Action.WAIT, original.next(snapshot(locked = true)))

        val recreated = BootVoiceRecoveryPolicy(
            bootCount = BOOT_COUNT,
            pendingBoot = original.pendingBoot,
            attemptedBoot = original.attemptedBoot,
        )
        // 进程恢复来源已变成系统重建，仍可续接此前真实开机创建的记录。
        recreated.onServiceStarted(fromBoot = false)
        assertEquals(Action.WAIT, recreated.next(snapshot(nowMillis = 2_000L, locked = true)))
        assertEquals(-1, recreated.attemptedBoot)
        assertEquals(Action.OPEN_HOME, recreated.next(snapshot(nowMillis = 3_000L)))
    }

    @Test fun processRecreatedAfterClaimUsesFallbackWithoutAnotherAutomaticLaunch() {
        val original = bootPolicy()
        assertEquals(Action.OPEN_HOME, original.next(snapshot()))

        val recreated = BootVoiceRecoveryPolicy(
            bootCount = BOOT_COUNT,
            pendingBoot = original.pendingBoot,
            attemptedBoot = original.attemptedBoot,
        )
        recreated.onServiceStarted(fromBoot = false)
        recreated.onServiceStarted(fromBoot = true)

        assertEquals(Phase.FALLBACK, recreated.phase)
        assertEquals(Action.SHOW_PROMPT, recreated.next(snapshot(nowMillis = 2_000L)))
        assertEquals(BOOT_COUNT, recreated.attemptedBoot)
        assertNull(recreated.deadlineMillis)
    }

    @Test fun nonBootServiceStartsWithoutPendingRecordCannotCreateAutomaticRecovery() {
        val policy = BootVoiceRecoveryPolicy(bootCount = BOOT_COUNT)

        // Worker、应用升级、系统重建均由调用层传入 fromBoot=false。
        repeat(3) { policy.onServiceStarted(fromBoot = false) }
        policy.onActivityResumed(1_100L)
        policy.onLaunchFailed()

        assertEquals(Action.NONE, policy.next(snapshot(nowMillis = 2_000L)))
        assertEquals(-1, policy.pendingBoot)
        assertEquals(-1, policy.attemptedBoot)
        assertFalse(policy.monitoring)
    }

    @Test fun aNewBootCanTryAgainWithRecordsFromThePreviousBoot() {
        val nextBoot = BOOT_COUNT + 1
        val policy = BootVoiceRecoveryPolicy(
            bootCount = nextBoot,
            pendingBoot = BOOT_COUNT,
            attemptedBoot = BOOT_COUNT,
        )

        policy.onServiceStarted(fromBoot = false)
        assertEquals(Action.NONE, policy.next(snapshot()))
        policy.onServiceStarted(fromBoot = true)

        assertEquals(Action.OPEN_HOME, policy.next(snapshot(nowMillis = 2_000L)))
        assertEquals(nextBoot, policy.pendingBoot)
        assertEquals(nextBoot, policy.attemptedBoot)
    }

    @Test fun unknownBootCountNeverCreatesAutomaticRecovery() {
        val policy = BootVoiceRecoveryPolicy(bootCount = -1)

        policy.onServiceStarted(fromBoot = true)
        policy.onActivityResumed(1_100L)
        policy.onLaunchFailed()

        assertEquals(Action.NONE, policy.next(snapshot(nowMillis = 2_000L)))
        assertEquals(-1, policy.attemptedBoot)
        assertFalse(policy.monitoring)
        assertNull(policy.deadlineMillis)
    }

    @Test fun silentlyBlockedLaunchFallsBackExactlyAfterFiveSeconds() {
        val policy = bootPolicy()
        assertEquals(Action.OPEN_HOME, policy.next(snapshot()))

        assertEquals(Action.WAIT, policy.next(snapshot(nowMillis = 5_999L)))
        assertEquals(Action.SHOW_PROMPT, policy.next(snapshot(nowMillis = 6_000L)))

        assertEquals(Phase.FALLBACK, policy.phase)
        assertNull(policy.deadlineMillis)
        policy.onServiceStarted(fromBoot = true)
        assertEquals(Action.SHOW_PROMPT, policy.next(snapshot(nowMillis = 6_100L)))
    }

    @Test fun resumedActivityStartsSeparateTwentySecondAudioTimeout() {
        val policy = bootPolicy()
        assertEquals(Action.OPEN_HOME, policy.next(snapshot()))
        policy.onActivityResumed(1_200L)

        assertEquals(Phase.WAITING_AUDIO, policy.phase)
        assertEquals(21_200L, policy.deadlineMillis)
        // 页面已到前台，原先五秒的页面启动期限不应再触发兜底。
        assertEquals(Action.WAIT, policy.next(snapshot(nowMillis = 6_000L, needsMicrophone = false)))
        assertEquals(Action.WAIT, policy.next(snapshot(nowMillis = 21_199L, needsMicrophone = false)))
        assertEquals(Action.SHOW_PROMPT, policy.next(snapshot(nowMillis = 21_200L, needsMicrophone = false)))
    }

    @Test fun repeatedResumeDoesNotExtendAudioInitializationTimeout() {
        val policy = bootPolicy()
        assertEquals(Action.OPEN_HOME, policy.next(snapshot()))
        policy.onActivityResumed(1_200L)
        policy.onActivityResumed(3_000L)
        policy.onActivityResumed(21_199L)

        assertEquals(21_200L, policy.deadlineMillis)
        assertEquals(Action.SHOW_PROMPT, policy.next(snapshot(nowMillis = 21_200L, needsMicrophone = false)))
    }

    @Test fun manuallyOpeningHomeAfterFallbackCanWaitForAudioAndRecover() {
        val policy = bootPolicy()
        assertEquals(Action.OPEN_HOME, policy.next(snapshot()))
        assertEquals(Action.SHOW_PROMPT, policy.next(snapshot(nowMillis = 6_000L)))

        // 自动拉起超时不妨碍用户稍后通过卡片、通知或桌面图标手动恢复。
        policy.onActivityResumed(8_000L)
        assertEquals(Phase.WAITING_AUDIO, policy.phase)
        assertEquals(28_000L, policy.deadlineMillis)
        assertEquals(Action.WAIT, policy.next(snapshot(nowMillis = 8_100L, needsMicrophone = false)))
        policy.onActivityResumed(8_200L)
        assertEquals(28_000L, policy.deadlineMillis)

        assertEquals(Action.RECOVERED, policy.next(snapshot(
            nowMillis = 9_000L,
            needsMicrophone = false,
            voiceReady = true,
        )))
        assertEquals(-1, policy.pendingBoot)
        assertEquals(BOOT_COUNT, policy.attemptedBoot)
        assertFalse(policy.monitoring)
        assertNull(policy.deadlineMillis)
    }

    @Test fun waitingWakeWithoutReadyAudioDoesNotCompleteRecovery() {
        val policy = bootPolicy()
        assertEquals(Action.OPEN_HOME, policy.next(snapshot()))
        policy.onActivityResumed(1_200L)

        // WAITING_WAKE 但 audioReady=false 时，调用方必须仍传 voiceReady=false。
        assertEquals(Action.WAIT, policy.next(snapshot(
            nowMillis = 1_300L,
            needsMicrophone = false,
            voiceReady = false,
        )))
        assertEquals(Phase.WAITING_AUDIO, policy.phase)
        assertEquals(BOOT_COUNT, policy.pendingBoot)
        assertTrue(policy.monitoring)
    }

    @Test fun readyAudioCompletesRecoveryAndClearsPendingWithoutResettingAttempt() {
        val policy = bootPolicy()
        assertEquals(Action.OPEN_HOME, policy.next(snapshot()))
        policy.onActivityResumed(1_200L)

        assertEquals(Action.RECOVERED, policy.next(snapshot(
            nowMillis = 1_300L,
            needsMicrophone = false,
            voiceReady = true,
        )))
        assertEquals(-1, policy.pendingBoot)
        assertEquals(BOOT_COUNT, policy.attemptedBoot)
        assertEquals(Phase.COMPLETE, policy.phase)
        assertFalse(policy.monitoring)
        assertNull(policy.deadlineMillis)

        val recreated = BootVoiceRecoveryPolicy(BOOT_COUNT, policy.pendingBoot, policy.attemptedBoot)
        recreated.onServiceStarted(fromBoot = true)
        assertEquals(Action.NONE, recreated.next(snapshot(nowMillis = 2_000L)))
    }

    @Test fun stoppedSessionDisabledAutostartOrMissingPermissionCancelsBeforeOpening() {
        val blockedSnapshots = listOf(
            snapshot(active = false),
            snapshot(restoreEnabled = false),
            snapshot(permissionsReady = false),
        )
        for (blocked in blockedSnapshots) {
            val policy = bootPolicy()
            assertEquals(Action.CANCELLED, policy.next(blocked))
            assertEquals(-1, policy.pendingBoot)
            assertFalse(policy.monitoring)
            assertNull(policy.deadlineMillis)

            policy.onActivityResumed(2_000L)
            policy.onLaunchFailed()
            assertEquals(Action.NONE, policy.next(blocked.copy(nowMillis = 30_000L)))
        }
    }

    @Test fun requirementsLostDuringLaunchCancelTimeoutInsteadOfShowingPrompt() {
        val blockedSnapshots = listOf(
            snapshot(nowMillis = 2_000L, active = false),
            snapshot(nowMillis = 2_000L, restoreEnabled = false),
            snapshot(nowMillis = 2_000L, permissionsReady = false),
        )
        for (blocked in blockedSnapshots) {
            val policy = bootPolicy()
            assertEquals(Action.OPEN_HOME, policy.next(snapshot()))
            assertEquals(Action.CANCELLED, policy.next(blocked))

            policy.onActivityResumed(3_000L)
            policy.onLaunchFailed()
            policy.onServiceStarted(fromBoot = true)
            assertEquals(Action.NONE, policy.next(blocked.copy(nowMillis = 30_000L)))
            assertEquals(-1, policy.pendingBoot)
            assertEquals(BOOT_COUNT, policy.attemptedBoot)
            assertFalse(policy.monitoring)
            assertNull(policy.deadlineMillis)
        }
    }

    @Test fun explicitStopAfterLaunchIgnoresLateResumeFailureAndBootCallbacks() {
        val policy = bootPolicy()
        assertEquals(Action.OPEN_HOME, policy.next(snapshot()))
        policy.cancel()

        policy.onActivityResumed(2_000L)
        policy.onLaunchFailed()
        policy.onServiceStarted(fromBoot = true)

        assertEquals(Action.NONE, policy.next(snapshot(nowMillis = 30_000L, active = false)))
        assertEquals(-1, policy.pendingBoot)
        assertFalse(policy.monitoring)
        assertNull(policy.deadlineMillis)
    }

    @Test fun stopWhileWaitingUnlockCannotBeRearmedByLateBootEvents() {
        val policy = bootPolicy()
        assertEquals(Action.WAIT, policy.next(snapshot(locked = true)))
        policy.cancel()

        // 用户已取消这次开机恢复；迟到广播不能在之后状态变化时重新抢前台。
        policy.onServiceStarted(fromBoot = true)
        assertEquals(Action.NONE, policy.next(snapshot(nowMillis = 2_000L)))
        policy.onActivityResumed(3_000L)
        policy.onLaunchFailed()
        assertEquals(Action.NONE, policy.next(snapshot(nowMillis = 30_000L)))
        assertEquals(-1, policy.pendingBoot)
        assertFalse(policy.monitoring)

        val recreated = BootVoiceRecoveryPolicy(BOOT_COUNT, policy.pendingBoot, policy.attemptedBoot)
        recreated.onServiceStarted(fromBoot = true)
        assertEquals(Action.NONE, recreated.next(snapshot(nowMillis = 31_000L)))
    }

    @Test fun launchExceptionImmediatelyFallsBackAndWaitsForUnlockToShowPrompt() {
        val policy = bootPolicy()
        assertEquals(Action.OPEN_HOME, policy.next(snapshot()))
        policy.onLaunchFailed()

        assertEquals(Action.WAIT, policy.next(snapshot(nowMillis = 1_100L, locked = true)))
        assertEquals(Action.WAIT, policy.next(snapshot(nowMillis = 1_200L, interactive = false)))
        assertEquals(Action.SHOW_PROMPT, policy.next(snapshot(nowMillis = 1_300L)))
        assertEquals(BOOT_COUNT, policy.attemptedBoot)
        assertNull(policy.deadlineMillis)
    }

    @Test fun voiceFailureUsesFallbackWithoutWaitingForAudioDeadline() {
        val policy = bootPolicy()
        assertEquals(Action.OPEN_HOME, policy.next(snapshot()))
        policy.onActivityResumed(1_200L)

        assertEquals(Action.SHOW_PROMPT, policy.next(snapshot(
            nowMillis = 1_300L,
            needsMicrophone = false,
            voiceFailed = true,
        )))
        assertEquals(Phase.FALLBACK, policy.phase)
        assertNull(policy.deadlineMillis)
    }

    @Test fun configuredRemoteHomeWaitsForUserToRecoverAudio() {
        val policy = bootPolicy()
        val remote = snapshot().copy(remoteHome = true)
        assertEquals(Action.WAIT, policy.next(remote.copy(locked = true)))
        assertEquals(Action.SHOW_PROMPT, policy.next(remote))
        assertEquals(Action.SHOW_PROMPT, policy.next(remote.copy(nowMillis = 10_000L)))
        assertNull(policy.deadlineMillis)
        policy.onActivityResumed(11_000L)
        assertEquals(Action.RECOVERED, policy.next(remote.copy(voiceReady = true)))
    }

    private fun bootPolicy() = BootVoiceRecoveryPolicy(bootCount = BOOT_COUNT).apply {
        onServiceStarted(fromBoot = true)
    }

    private fun snapshot(
        nowMillis: Long = 1_000L,
        active: Boolean = true,
        restoreEnabled: Boolean = true,
        permissionsReady: Boolean = true,
        interactive: Boolean = true,
        locked: Boolean = false,
        needsMicrophone: Boolean = true,
        voiceReady: Boolean = false,
        voiceFailed: Boolean = false,
    ) = Snapshot(
        nowMillis = nowMillis,
        active = active,
        restoreEnabled = restoreEnabled,
        permissionsReady = permissionsReady,
        interactive = interactive,
        locked = locked,
        needsMicrophone = needsMicrophone,
        voiceReady = voiceReady,
        voiceFailed = voiceFailed,
    )

    companion object {
        private const val BOOT_COUNT = 42
    }
}
