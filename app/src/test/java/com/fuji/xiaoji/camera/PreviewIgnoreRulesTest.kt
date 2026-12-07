package com.fuji.xiaoji.camera

import org.junit.Assert.*
import org.junit.Test

class PreviewIgnoreRulesTest {
    private val rule = PreviewIgnoreRule("com.example.camera", "com.example.camera.PreviewActivity")
    private val rules = listOf(rule)

    @Test fun onlyBothExactFieldsMatchAndAnotherPageOfTheSameAppContinues() {
        assertEquals(PreviewIgnoreDecision.IGNORE, decide(rule.packageName, rule.activity))
        assertEquals(PreviewIgnoreDecision.ALLOW, decide(rule.packageName, "com.example.camera.SettingsActivity"))
        assertEquals(PreviewIgnoreDecision.ALLOW, decide("com.other.camera", rule.activity))
        assertEquals(PreviewIgnoreDecision.ALLOW, decide(rule.packageName, rule.activity + "Detail"))
        assertEquals(PreviewIgnoreDecision.ALLOW, decide(rule.packageName.uppercase(), rule.activity))
    }

    @Test fun missingOrEstimatedForegroundDoesNotSilentlySuppressTheAlarm() {
        assertEquals(PreviewIgnoreDecision.UNKNOWN, decide(null, rule.activity))
        assertEquals(PreviewIgnoreDecision.UNKNOWN, decide(rule.packageName, null))
        assertEquals(PreviewIgnoreDecision.UNKNOWN, decide(rule.packageName, ""))
        assertEquals(PreviewIgnoreDecision.UNKNOWN, decide(rule.packageName, rule.activity, exact = false))
        assertTrue(PreviewOpenRequest(PreviewLaunchOrigin.BSD).allow(PreviewIgnoreDecision.UNKNOWN))
    }

    @Test fun manualAndReverseSignalsRemainAvailableButMessagesAndTurnsAreFiltered() {
        for (origin in listOf(PreviewLaunchOrigin.MANUAL, PreviewLaunchOrigin.REVERSE)) {
            assertEquals(PreviewIgnoreDecision.ALLOW,
                PreviewIgnoreRules.decide(rules, origin, rule.packageName, rule.activity, exact = true))
        }
        for (origin in listOf(PreviewLaunchOrigin.TURN, PreviewLaunchOrigin.MESSAGE, PreviewLaunchOrigin.BSD)) {
            assertEquals(PreviewIgnoreDecision.IGNORE,
                PreviewIgnoreRules.decide(rules, origin, rule.packageName, rule.activity, exact = true))
        }
    }

    @Test fun ignoredDelayedRequestCannotOpenAfterTheProtectedPageIsGone() {
        val turn = PreviewOpenRequest(PreviewLaunchOrigin.TURN)
        assertTrue(turn.allow(PreviewIgnoreDecision.ALLOW))
        assertFalse(turn.allow(PreviewIgnoreDecision.IGNORE))
        assertFalse(turn.allow(PreviewIgnoreDecision.ALLOW))
        assertFalse(turn.allow(PreviewIgnoreDecision.UNKNOWN))
        assertTrue(PreviewOpenRequest(PreviewLaunchOrigin.TURN).allow(PreviewIgnoreDecision.ALLOW))
    }

    @Test fun discardingAnExistingAlarmDisablesItsPendingBringToFront() {
        val alarm = PreviewOpenRequest(PreviewLaunchOrigin.BSD)
        assertTrue(alarm.allow(PreviewIgnoreDecision.ALLOW))
        alarm.discard()
        assertFalse(alarm.allow(PreviewIgnoreDecision.ALLOW))
    }

    @Test fun ignoredAlarmCancelsPendingTurnsButPreservesPendingReverse() {
        val turn = PreviewOpenRequest(PreviewLaunchOrigin.TURN)
        val reverse = PreviewOpenRequest(PreviewLaunchOrigin.REVERSE)
        assertTrue(turn.canCancel(onlyFiltered = true))
        assertFalse(reverse.canCancel(onlyFiltered = true))
        // 正常告警接管或收到新的物理档位时仍要取消旧倒车请求。
        assertTrue(reverse.canCancel(onlyFiltered = false))
    }

    @Test fun ignoredAlarmOrMessageDoesNotDiscardTheDeferredReverse() {
        for (origin in listOf(PreviewLaunchOrigin.BSD, PreviewLaunchOrigin.MESSAGE)) {
            val deferred = DeferredPreviewOpen()
            val alarm = PreviewOpenRequest(PreviewLaunchOrigin.BSD)
            var reverseOpened = 0
            assertTrue(deferred.defer(alarm, PreviewOpenRequest(PreviewLaunchOrigin.REVERSE)) { reverseOpened++ })
            assertFalse(PreviewOpenRequest(origin).allow(PreviewIgnoreDecision.IGNORE))
            assertFalse(deferred.discard(onlyFiltered = true))
            deferred.take()?.invoke()
            assertEquals(1, reverseOpened)
            assertNull(deferred.take())
        }
    }

    @Test fun ignoredTurnAndNeutralBothPreventOldPhysicalDirectionsFromReplaying() {
        val deferred = DeferredPreviewOpen()
        val alarm = PreviewOpenRequest(PreviewLaunchOrigin.BSD)
        var opened = 0
        val turn = PreviewOpenRequest(PreviewLaunchOrigin.TURN)
        deferred.defer(alarm, turn) { opened++ }
        assertTrue(deferred.discard(onlyFiltered = true))
        assertFalse(turn.allow(PreviewIgnoreDecision.ALLOW))
        assertNull(deferred.take())

        deferred.defer(alarm, PreviewOpenRequest(PreviewLaunchOrigin.REVERSE)) { opened++ }
        assertTrue(deferred.discard(onlyFiltered = false))
        assertNull(deferred.take())
        deferred.defer(alarm, PreviewOpenRequest(PreviewLaunchOrigin.REVERSE)) { opened++ }
        assertTrue(deferred.defer(alarm, PreviewOpenRequest(PreviewLaunchOrigin.TURN), open = null))
        assertNull(deferred.take())
        assertEquals(0, opened)
    }

    @Test fun discardedAlarmCannotHoldNewLegitimateTurnOrReverseUntilItsOldTimeout() {
        val deferred = DeferredPreviewOpen()
        val alarm = PreviewOpenRequest(PreviewLaunchOrigin.BSD)
        alarm.discard()
        for (origin in listOf(PreviewLaunchOrigin.TURN, PreviewLaunchOrigin.REVERSE)) {
            val next = PreviewOpenRequest(origin)
            assertTrue(next.allow(PreviewIgnoreDecision.ALLOW))
            assertFalse(deferred.defer(alarm, next) { fail("不能被已忽略告警延迟") })
            assertNull(deferred.take())
        }
    }

    @Test fun emptyConfigurationLeavesOriginalBehaviorUnchanged() {
        assertEquals(emptyList<PreviewIgnoreRule>(), PreviewIgnoreRules.parse("[]"))
        assertEquals(PreviewIgnoreDecision.ALLOW,
            PreviewIgnoreRules.decide(emptyList(), PreviewLaunchOrigin.BSD, null, null, exact = false))
    }

    @Test fun configurationParsesFullComponentsAndDeduplicates() {
        val json = """[{"packageName":"${rule.packageName}","activity":"${rule.activity}"},
            {"packageName":"${rule.packageName}","activity":"${rule.activity}"}]"""
        assertEquals(rules, PreviewIgnoreRules.parse(json))
    }

    @Test fun incompleteWildcardRelativeAndExtraFieldsAreRejectedInsteadOfMatchingTheWholeApp() {
        val invalid = listOf(
            "{}", "[] true", "[null]",
            """[{"packageName":"com.example.camera"}]""",
            """[{"packageName":"com.example.camera","activity":""}]""",
            """[{"packageName":"com.example.camera","activity":"*"}]""",
            """[{"packageName":"com.example.camera","activity":".PreviewActivity"}]""",
            """[{"packageName":"com.example.camera","activity":true}]""",
            """[{"packageName":"com.example.camera","activity":"com.example.camera.PreviewActivity","all":true}]""",
        )
        for (json in invalid) assertThrows(IllegalArgumentException::class.java) { PreviewIgnoreRules.parse(json) }
    }

    private fun decide(packageName: String?, activity: String?, exact: Boolean = true) =
        PreviewIgnoreRules.decide(rules, PreviewLaunchOrigin.BSD, packageName, activity, exact)
}
