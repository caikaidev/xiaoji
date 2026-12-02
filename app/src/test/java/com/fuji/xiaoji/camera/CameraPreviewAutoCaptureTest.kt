package com.fuji.xiaoji.camera

import org.junit.Assert.*
import org.junit.Test

class CameraPreviewAutoCaptureTest {
    private val capture = CameraPreviewAutoCapture()
    private val overview = CameraMode.OVERVIEW
    private val right = CameraMode.CH4

    private fun signal(name: String, at: Long, mode: CameraMode = overview, render: CameraMode = mode,
                       page: Long = 1): CameraPreviewAutoCapture.Request {
        capture.requested(page, name, mode, render, "id-$at", at)
        return requireNotNull(capture.current)
    }

    @Test fun repeatedCallbacksKeepTheActivePictureAndOnlyRecaptureAfterTwentySeconds() {
        val first = signal("bsd", 0)
        assertTrue(capture.acquire(first, "stream-1", 0))
        for (at in listOf(1L, 800L, 4_000L, 19_999L)) {
            val repeat = signal("bsd", at)
            assertEquals(first.picture, repeat.picture)
            assertFalse(capture.acquire(repeat, "stream-1", at))
        }
        val next = signal("bsd", 20_000)
        assertTrue(capture.acquire(next, "stream-1", 20_000))
        assertEquals("id-20000", next.traceId)
    }

    @Test fun changingDirectionFramingOrSurfaceCanStartANewSampleWithinTheSamePage() {
        val turn = signal("right", 0, right)
        assertTrue(capture.acquire(turn, "a", 0))
        val whole = signal("right", 100, right, overview)
        assertFalse(capture.acquire(turn, "a", 100))
        assertTrue(capture.acquire(whole, "a", 100))
        assertTrue(capture.acquire(whole, "restored", 200))
        assertTrue(capture.acquire(signal("bsd", 300), "restored", 300))
    }

    @Test fun burstsAreBoundedAcrossPagesAndRejectedRequestsCanRetry() {
        repeat(4) { page ->
            assertTrue(capture.acquire(signal("bsd", page.toLong(), page = page.toLong()), "a", page.toLong()))
        }
        val fifth = signal("left", 4, CameraMode.CH3)
        var retryIn = 0L
        assertFalse(capture.acquire(fifth, "b", 3_999) { retryIn = it })
        assertEquals(1L, retryIn)
        assertTrue(capture.acquire(fifth, "b", 4_000))
    }

    @Test fun noSurfaceUntilLaterDoesNotSpendBudgetAndStalePageCannotClearANewRequest() {
        repeat(10) { signal("bsd", it.toLong()) }
        val rightTurn = signal("right", 10, right, page = 2)
        capture.clear(1)
        assertTrue(capture.acquire(rightTurn, "late", 45_000))
        capture.requested(2, null, right, right, "manual", 46_000)
        assertNull(capture.current)
        assertFalse(capture.acquire(rightTurn, "late", 66_000))
    }
}
