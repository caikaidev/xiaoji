package com.fuji.xiaoji.camera

import com.fuji.xiaoji.camera.BsdAlarmCountdown.Phase
import org.junit.Assert.*
import org.junit.Test

class BsdAlarmCountdownTest {
    private var now = 0L
    private val queue = mutableMapOf<Runnable, Long>()
    private val outcomes = mutableListOf<Phase>()
    private val timer = BsdAlarmCountdown(
        schedule = { task, delay -> queue[task] = now + delay },
        unschedule = { queue.remove(it) },
    )

    private fun update(phase: Phase, newSignal: Boolean = false) {
        timer.update(phase, newSignal) { outcomes.add(it) }
    }

    private fun advanceTo(time: Long) {
        now = time
        for ((task, deadline) in queue.toMap()) {
            if (deadline <= now) {
                queue.remove(task)
                task.run()
            }
        }
    }

    @Test fun firstFrameAfterLongWaitGetsFullFiveSeconds() {
        update(Phase.WAITING_FOR_PICTURE, true)
        val stale = queue.keys.single()
        advanceTo(12_000)
        update(Phase.SHOWING_PICTURE)
        stale.run()
        advanceTo(16_999)
        assertTrue(outcomes.isEmpty())
        advanceTo(17_000)
        assertEquals(listOf(Phase.SHOWING_PICTURE), outcomes)
    }

    @Test fun repeatedFramesDoNotRenewButAnotherAlarmDoes() {
        update(Phase.SHOWING_PICTURE, true)
        advanceTo(4_987)
        val previous = queue.keys.single()
        update(Phase.SHOWING_PICTURE, true)
        previous.run()
        advanceTo(8_000)
        update(Phase.SHOWING_PICTURE)
        advanceTo(9_986)
        assertTrue(outcomes.isEmpty())
        advanceTo(9_987)
        assertEquals(listOf(Phase.SHOWING_PICTURE), outcomes)
    }

    @Test fun interruptionRequiresFiveContinuousSecondsAfterReturn() {
        update(Phase.SHOWING_PICTURE, true)
        advanceTo(4_990)
        val interrupted = queue.keys.single()
        update(Phase.WAITING_FOR_PICTURE)
        advanceTo(7_000)
        update(Phase.SHOWING_PICTURE)
        interrupted.run()
        advanceTo(11_999)
        assertTrue(outcomes.isEmpty())
        advanceTo(12_000)
        assertEquals(listOf(Phase.SHOWING_PICTURE), outcomes)
    }

    @Test fun noPictureIsABoundedFailureEvenWithRepeatedSignals() {
        update(Phase.WAITING_FOR_PICTURE, true)
        advanceTo(29_000)
        update(Phase.WAITING_FOR_PICTURE, true)
        advanceTo(30_000)
        assertEquals(listOf(Phase.WAITING_FOR_PICTURE), outcomes)
        advanceTo(90_000)
        update(Phase.SHOWING_PICTURE, true)
        advanceTo(95_000)
        assertEquals(listOf(Phase.WAITING_FOR_PICTURE, Phase.SHOWING_PICTURE), outcomes)
    }

    @Test fun cancelledTaskCannotCloseNewPage() {
        update(Phase.SHOWING_PICTURE, true)
        val old = queue.keys.single()
        timer.cancel()
        update(Phase.WAITING_FOR_PICTURE, true)
        old.run()
        advanceTo(5_000)
        assertTrue(outcomes.isEmpty())
        assertEquals(1, queue.size)
    }

    @Test fun ignoredAlarmCannotCreateACountdownOrScheduleADeferredOpen() {
        val request = PreviewOpenRequest(PreviewLaunchOrigin.BSD)
        assertFalse(request.allow(PreviewIgnoreDecision.IGNORE))
        assertFalse(timer.update(Phase.WAITING_FOR_PICTURE, true, allowUpdate = !request.ignored) { outcomes.add(it) })
        advanceTo(60_000)
        assertTrue(queue.isEmpty())
        assertTrue(outcomes.isEmpty())
        assertFalse(request.allow(PreviewIgnoreDecision.ALLOW))
    }

    @Test fun suppressedAlarmRecoveryKeepsTheOldDeadlineAndCannotRenewIt() {
        val request = PreviewOpenRequest(PreviewLaunchOrigin.BSD)
        update(Phase.SHOWING_PICTURE, true)
        advanceTo(4_000)
        request.discard()
        assertFalse(timer.update(Phase.WAITING_FOR_PICTURE, true, allowUpdate = !request.ignored) { outcomes.add(it) })
        advanceTo(4_999)
        assertTrue(outcomes.isEmpty())
        advanceTo(5_000)
        assertEquals(listOf(Phase.SHOWING_PICTURE), outcomes)
        assertTrue(queue.isEmpty())
    }
}
