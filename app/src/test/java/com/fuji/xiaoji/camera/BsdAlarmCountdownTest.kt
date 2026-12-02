package com.fuji.xiaoji.camera

import org.junit.Assert.*
import org.junit.Test

class BsdAlarmCountdownTest {
    private var now = 0L
    private val queue = mutableMapOf<Runnable, Long>()
    private val timer = BsdAlarmCountdown(
        schedule = { task, delay -> queue[task] = now + delay },
        unschedule = { queue.remove(it) },
    )

    private fun advanceTo(time: Long) {
        now = time
        for ((task, deadline) in queue.toMap()) {
            if (deadline <= now) {
                queue.remove(task)
                task.run()
            }
        }
    }

    @Test fun closesOnceAfterFiveSecondsOfSilence() {
        var closes = 0
        timer.renew { closes++ }
        val original = queue.keys.single()
        advanceTo(4_999)
        assertEquals(1, queue.size)
        assertEquals(0, closes)
        advanceTo(5_000)
        original.run()
        assertEquals(1, closes)
        assertTrue(queue.isEmpty())
    }

    @Test fun callbackJustBeforeExpiryRestartsTheFullWindow() {
        var closes = 0
        timer.renew { fail("旧回调不应关页") }
        val stale = queue.keys.single()
        advanceTo(4_987)
        timer.renew { closes++ }
        assertEquals(1, queue.size)
        stale.run()
        advanceTo(9_986)
        assertEquals(0, closes)
        advanceTo(9_987)
        assertEquals(1, closes)
    }

    @Test fun cancelDisarmsEvenPreviouslyQueuedCallback() {
        timer.renew { fail("已取消的回调不应关页") }
        val stale = queue.keys.single()
        timer.cancel()
        assertTrue(queue.isEmpty())
        var closes = 0
        timer.renew { closes++ }
        stale.run()
        advanceTo(5_000)
        assertEquals(1, closes)
    }
}
