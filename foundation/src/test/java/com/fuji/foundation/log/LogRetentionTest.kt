package com.fuji.foundation.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class LogRetentionTest {

    private val today = LocalDate.of(2026, 10, 18)

    @Test
    fun fileName_roundTrips() {
        val name = LogRetention.fileName("xiaoji", today)
        assertEquals("xiaoji-2026-10-18.log", name)
        assertEquals(today, LogRetention.parseDate("xiaoji", name))
    }

    @Test
    fun parseDate_ignoresOtherFiles() {
        assertNull(LogRetention.parseDate("xiaoji", "other-2026-10-18.log"))
        assertNull(LogRetention.parseDate("xiaoji", "xiaoji-2026-10-18.txt"))
        assertNull(LogRetention.parseDate("xiaoji", "xiaoji-latest.log"))
    }

    @Test
    fun retainThreeDays_keepsTodayAndTwoDaysBefore() {
        fun expired(date: LocalDate) =
            LogRetention.isExpired("xiaoji", LogRetention.fileName("xiaoji", date), today, 3)

        assertFalse(expired(today))
        assertFalse(expired(today.minusDays(1)))
        assertFalse(expired(today.minusDays(2)))
        assertTrue(expired(today.minusDays(3)))
        assertTrue(expired(today.minusDays(30)))
    }

    @Test
    fun nonPositiveRetain_keepsToday() {
        val name = LogRetention.fileName("xiaoji", today)
        assertFalse(LogRetention.isExpired("xiaoji", name, today, 0))
        assertTrue(LogRetention.isExpired("xiaoji", LogRetention.fileName("xiaoji", today.minusDays(1)), today, 0))
    }

    @Test
    fun otherFiles_neverExpire() {
        assertFalse(LogRetention.isExpired("xiaoji", "other-2020-01-01.log", today, 3))
    }
}
