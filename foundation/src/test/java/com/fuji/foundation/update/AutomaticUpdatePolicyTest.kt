package com.fuji.foundation.update

import org.junit.Assert.*
import org.junit.Test

class AutomaticUpdatePolicyTest {
    @Test fun onlyHigherVersionsAndMatchingArchives() {
        assertFalse(AutomaticUpdatePolicy.isNewer(19, null))
        assertFalse(AutomaticUpdatePolicy.isNewer(19, 18))
        assertFalse(AutomaticUpdatePolicy.isNewer(19, 19))
        assertTrue(AutomaticUpdatePolicy.isNewer(19, 20))
        assertTrue(AutomaticUpdatePolicy.matchesArchive(19, 20, 20))
        assertFalse(AutomaticUpdatePolicy.matchesArchive(19, 20, 19))
        assertFalse(AutomaticUpdatePolicy.matchesArchive(19, 20, 21))
        assertFalse(AutomaticUpdatePolicy.matchesArchive(20, 20, 20))
    }

    @Test fun retryIsThrottledForSameTargetButNewerTargetCanProceed() {
        val first = 1_000L
        val next = first + AutomaticUpdatePolicy.RETRY_INTERVAL_MS
        assertTrue(AutomaticUpdatePolicy.canAttempt(19, 20, -1, 0, first))
        assertFalse(AutomaticUpdatePolicy.canAttempt(19, 20, 20, first, first))
        assertFalse(AutomaticUpdatePolicy.canAttempt(19, 20, 20, first, next - 1))
        assertTrue(AutomaticUpdatePolicy.canAttempt(19, 20, 20, first, next))
        assertTrue(AutomaticUpdatePolicy.canAttempt(19, 21, 20, first, first))
        assertFalse(AutomaticUpdatePolicy.canAttempt(20, 20, 20, first, next))
        assertTrue(AutomaticUpdatePolicy.canAttempt(19, 20, 20, first, first - 1))
    }
    @Test fun noProgressTimeoutAndPromptDeferral() {
        val start = 1000L
        assertFalse(AutomaticUpdatePolicy.stalled(start, start + AutomaticUpdatePolicy.STALL_TIMEOUT_MS - 1))
        assertTrue(AutomaticUpdatePolicy.stalled(start, start + AutomaticUpdatePolicy.STALL_TIMEOUT_MS))
        assertFalse(AutomaticUpdatePolicy.stalled(start, start - 1))
        assertFalse(AutomaticUpdatePolicy.promptDue(start + AutomaticUpdatePolicy.RETRY_INTERVAL_MS, start))
        assertTrue(AutomaticUpdatePolicy.promptDue(start, start))
    }
}
