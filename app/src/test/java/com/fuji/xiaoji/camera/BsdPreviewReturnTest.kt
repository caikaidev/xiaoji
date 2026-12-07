package com.fuji.xiaoji.camera

import com.fuji.foundation.foreground.ForegroundAppSnapshot
import org.junit.Assert.*
import org.junit.Test

class BsdPreviewReturnTest {
    private val owner = BsdPreviewReturn(4, "xiaoji", "hik", 100)
    private fun sample(pkg: String, task: Int, time: Long = 101, display: Int = 0, exact: Boolean = true) =
        ForegroundAppSnapshot(pkg, "Page", display, time, "test", hasExactTaskData = exact, taskId = task)

    @Test fun onlyConfirmedPreviewOnOriginalDisplayCanReturn() {
        assertFalse(owner.observe(sample("hik", 9, 99)))
        assertFalse(owner.observe(sample("xiaoji", 4)))
        assertFalse(owner.observe(sample("hik", 9, exact = false)))
        assertFalse(owner.observe(sample("hik", 9, display = 2)))
        assertTrue(owner.observe(sample("hik", 9, 105)))
    }

    @Test fun leavingPreviewCancelsEvenIfUserManuallyReopensIt() {
        assertTrue(owner.observe(sample("hik", 9)))
        assertFalse(owner.observe(sample("navigation", 6, 102)))
        assertFalse(owner.observe(sample("hik", 9, 103)))
        assertTrue(owner.cancelled)
    }

    @Test fun switchedTaskOfSamePackageOrLockedScreenCancelsReturn() {
        assertTrue(owner.observe(sample("hik", 9)))
        assertFalse(owner.observe(sample("hik", 10, 102)))
        val locked = BsdPreviewReturn(4, "xiaoji", "hik", 100)
        locked.observe(ForegroundAppSnapshot(null, null, 0, 103, "test", error = "keyguard_locked"))
        assertFalse(locked.observe(sample("hik", 9, 104)))
    }
}
