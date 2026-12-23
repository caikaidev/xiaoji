package com.fuji.xiaoji.camera

import org.junit.Assert.*
import org.junit.Test

class BsdAlarmWindowTest {
    private class Fixture {
        var time = 0L
        var due = 0L
        var timer: Runnable? = null
        val ended = mutableListOf<Long>()
        val window = BsdAlarmWindow({ time }, { task, delay ->
            check(timer == null)
            timer = task
            due = time + delay
        }, { if (timer === it) timer = null })

        fun receive(at: Long, processedAt: Long = at): BsdAlarmWindow.Signal {
            time = processedAt
            window.received(at)
            return window.accept(at) { ended.add(at) }
        }

        fun fire(at: Long) {
            check(due <= at)
            time = at
            val task = checkNotNull(timer)
            timer = null
            task.run()
        }
    }

    @Test fun oneCallbackEndsFiveSecondsAfterReceiptEvenIfMainThreadWasBusy() {
        val f = Fixture()
        assertEquals(BsdAlarmWindow.Signal.FIRST, f.receive(100, 950))
        assertEquals(5100L, f.due)
        f.fire(5100)
        assertEquals(listOf(100L), f.ended)
        assertNull(f.timer)
        assertEquals(BsdAlarmWindow.Signal.FIRST, f.receive(5200))
    }

    @Test fun repeatsExtendOriginalRoundAndOutOfOrderCallbackCannotShortenIt() {
        val f = Fixture()
        f.receive(0)
        assertEquals(BsdAlarmWindow.Signal.CONTINUING, f.receive(4000))
        assertEquals(BsdAlarmWindow.Signal.STALE, f.receive(3900, 4100))
        f.fire(5000)
        assertEquals(9000L, f.due)
        f.receive(8500)
        f.fire(9000)
        assertTrue(f.ended.isEmpty())
        f.fire(13500)
        assertEquals(listOf(0L), f.ended)
    }

    @Test fun receiptWaitingInMainQueueAlsoPreventsEarlyReturn() {
        val f = Fixture()
        f.receive(0)
        f.window.received(4999)
        f.fire(5000)
        assertEquals(9999L, f.due)
        assertEquals(BsdAlarmWindow.Signal.CONTINUING, f.receive(4999, 5020))
        f.fire(9999)
        assertEquals(listOf(0L), f.ended)
    }

    @Test fun incomingSignalDuringForegroundCheckDefersExpiry() {
        val f = Fixture()
        f.window.received(0)
        var checks = 0
        f.window.accept(0) {
            if (++checks == 1) f.window.received(4999)
            if (f.window.isQuiet()) f.ended.add(f.time)
        }
        f.fire(5000)
        assertTrue(f.ended.isEmpty())
        assertEquals(BsdAlarmWindow.Signal.CONTINUING, f.receive(4999, 5001))
        f.fire(9999)
        assertEquals(listOf(9999L), f.ended)
    }

    @Test fun stoppedOrSupersededTimerCannotRestoreAnOldTask() {
        val f = Fixture()
        f.receive(0)
        val old = f.timer!!
        f.receive(5500)
        old.run()
        assertTrue(f.ended.isEmpty())
        val next = f.timer!!
        f.window.cancel()
        next.run()
        assertTrue(f.ended.isEmpty())
        assertEquals(BsdAlarmWindow.Signal.STALE, f.receive(6000, 12000))
        assertNull(f.timer)
    }
}
