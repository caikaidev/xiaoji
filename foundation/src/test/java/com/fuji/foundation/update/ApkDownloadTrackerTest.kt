package com.fuji.foundation.update

import org.junit.Assert.*
import org.junit.Test

class ApkDownloadTrackerTest {
    private var savedId = -1L
    private val active = mutableSetOf<Long>()
    private fun tracker() = ApkDownloadTracker({ savedId }, { savedId = it }, { it in active })

    @Test fun `保存下载任务后新实例仍能识别下载中`() {
        val tracker = tracker()
        assertFalse(tracker.isDownloading())
        active.add(42)
        tracker.started(42)
        assertTrue(tracker.isDownloading())
        assertTrue(tracker().isDownloading())
    }

    @Test fun `终态不阻塞重试且保留任务号供完成广播处理`() {
        for (id in 1L..3L) {
            active.add(id)
            val tracker = tracker()
            tracker.started(id)
            assertTrue(tracker.isDownloading())
            active.remove(id)
            assertFalse(tracker.isDownloading())
            assertEquals(id, savedId)
            tracker.finished(id)
            assertEquals(-1L, savedId)
        }
    }

    @Test fun `旧任务完成不能清除新任务`() {
        val tracker = tracker()
        active.add(2)
        tracker.started(2)
        tracker.finished(1)
        assertTrue(tracker.isDownloading())
        tracker.finished(2)
        assertFalse(tracker.isDownloading())
    }

    @Test fun `查询失败时保留任务以免重复下载`() {
        savedId = 42
        val tracker = ApkDownloadTracker({ savedId }, { savedId = it }, { throw IllegalStateException("查询失败") })
        assertThrows(IllegalStateException::class.java) { tracker.isDownloading() }
        assertEquals(42L, savedId)
    }
}
