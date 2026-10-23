package com.fuji.xiaoji.voice

import org.junit.Assert.*
import org.junit.Test

class VoiceCommandDeliveryTest {
    private var time = 0L
    private val delivery = VoiceCommandDelivery { time }

    @Test fun waitsForReadyAndOnlyDispatchesOnce() {
        val command = delivery.offer("打开视频", 1) { fail("不应失败") }
        assertFalse(command.sent)
        assertEquals(command.id, delivery.take()?.id)
        assertNull(delivery.take())
        assertTrue(delivery.accept(command.id))
        assertFalse(delivery.accept(command.id))
    }

    @Test fun reloadPreservesWaitingButNeverReplaysSentCommand() {
        var error: String? = null
        val command = delivery.offer("打开视频", 1) { error = it }
        delivery.pageLost()
        assertEquals(command.id, delivery.take()?.id)
        delivery.pageLost()
        assertEquals("PAGE_UNLOADED", error)
        assertNull(delivery.take())
        assertFalse(delivery.accept(command.id))
    }

    @Test fun deadlineRejectsLateAckEvenBeforeTicker() {
        var error: String? = null
        val command = delivery.offer("打开视频", 1) { error = it }
        delivery.take()
        time = 15_000
        assertFalse(delivery.accept(command.id))
        assertEquals("TIMEOUT", error)
    }

    @Test fun cancellationAndNewRoundRejectOldAck() {
        val old = delivery.offer("打开视频", 1) {}
        delivery.take()
        delivery.cancelOtherRound(null)
        val fresh = delivery.offer("关闭视频", 2) {}
        delivery.take()
        assertFalse(delivery.accept(old.id))
        assertTrue(delivery.accept(fresh.id))
    }

    @Test fun sameTextIsNewCommandAndSupersedesPreviousRound() {
        var error: String? = null
        val old = delivery.offer("打开视频", 1) { error = it }
        val fresh = delivery.offer("打开视频", 2) {}
        assertEquals("SUPERSEDED", error)
        assertNotEquals(old.id, fresh.id)
    }

    @Test fun waitingExpiresWithoutAWebView() {
        var calls = 0
        delivery.offer("打开视频", 1) { calls++ }
        time = 16_000
        delivery.tick()
        delivery.tick()
        assertNull(delivery.take())
        assertEquals(1, calls)
    }
}
