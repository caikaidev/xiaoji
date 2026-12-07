package com.fuji.foundation.foreground

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundStateTest {
    private fun task(
        id: Int, display: Int = 0, visible: Boolean = true, focused: Boolean = true,
        activity: String = "sample.PreviewActivity",
    ) = ForegroundTask("sample", activity, display, id, visible, focused)

    @Test fun selectsOnlyTheFocusedVisibleTaskOnRequestedDisplay() {
        val expected = task(3)
        assertEquals(expected, selectForegroundTask(listOf(
            task(1, display = 1), task(2, focused = false), expected,
        ), 0))
    }

    @Test fun backgroundOrUnfocusedTaskDoesNotBecomeForeground() {
        assertNull(selectForegroundTask(listOf(task(1, visible = false), task(2, focused = false)), 0))
    }

    @Test fun conflictingFocusIsUnknownInsteadOfChoosingTheFirstTask() {
        assertNull(selectForegroundTask(listOf(task(1), task(2)), 0))
    }

    @Test fun missingActivityCannotMatchAPageRule() {
        assertNull(selectForegroundTask(listOf(task(1, activity = "")), 0))
        val incomplete = ForegroundAppSnapshot("sample", null, 0, 1L, "usage_events")
        assertFalse(incomplete.isKnown)
    }

    @Test fun errorDoesNotBecomeAKnownForegroundEvenIfComponentWasProvided() {
        assertFalse(ForegroundAppSnapshot("sample", "sample.Preview", 0, 1, "system_tasks", "failed").isKnown)
        assertTrue(ForegroundAppSnapshot("sample", "sample.Preview", 0, 1, "system_tasks").isKnown)
    }

    @Test fun pausedActivityIsNotKeptAsLastUsedForeground() {
        val tracker = UsageForegroundTracker()
        tracker.onResumed("sample", "sample.Preview", 1)
        tracker.onPausedOrStopped("sample", "sample.Preview")
        assertNull(tracker.current())
    }

    @Test fun latePauseOfPreviousPageDoesNotClearTheNewPage() {
        val tracker = UsageForegroundTracker()
        tracker.onResumed("sample", "sample.List", 1)
        tracker.onResumed("sample", "sample.Preview", 2)
        tracker.onPausedOrStopped("sample", "sample.List")
        assertEquals("sample.Preview", tracker.current()?.className)
    }

    @Test fun multipleResumedAppsAreAmbiguousUntilOnlyOneRemains() {
        val tracker = UsageForegroundTracker()
        tracker.onResumed("map", "map.Main", 1)
        tracker.onResumed("video", "video.Preview", 2)
        assertNull(tracker.current())
        tracker.onPausedOrStopped("map", "map.Main")
        assertEquals("video", tracker.current()?.packageName)
    }

    @Test fun lockOrScreenOffDiscardsUsageState() {
        val tracker = UsageForegroundTracker()
        tracker.onResumed("sample", "sample.Preview", 1)
        tracker.clear()
        assertNull(tracker.current())
    }

    @Test fun absentClassDoesNotInventAnActivityAndUnknownPauseClearsThePackage() {
        val tracker = UsageForegroundTracker()
        tracker.onResumed("sample", null, 1)
        assertNull(tracker.current())
        tracker.onResumed("sample", "sample.Preview", 2)
        tracker.onPausedOrStopped("sample", null)
        assertNull(tracker.current())
    }

    @Test fun replayingOverlapKeepsTheFinalLifecycleState() {
        val tracker = UsageForegroundTracker()
        repeat(2) {
            tracker.onResumed("sample", "sample.List", 1)
            tracker.onResumed("sample", "sample.Preview", 2)
            tracker.onPausedOrStopped("sample", "sample.List")
        }
        assertEquals(UsageForegroundTracker.Activity("sample", "sample.Preview", 2), tracker.current())
    }
}
