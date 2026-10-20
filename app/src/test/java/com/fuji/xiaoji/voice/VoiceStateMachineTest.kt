package com.fuji.xiaoji.voice

import com.fuji.xiaoji.voice.VoiceStateMachine.Action
import com.fuji.xiaoji.voice.VoiceStateMachine.Event
import com.fuji.xiaoji.voice.VoiceStateMachine.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceStateMachineTest {

    private fun ready() = VoiceStateMachine().apply { handle(Event.Ready) }

    @Test
    fun ready_startsWakeOnce() {
        val sm = VoiceStateMachine()
        assertEquals(listOf(Action.StartWake), sm.handle(Event.Ready))
        assertEquals(State.WaitingWake, sm.state)
        assertTrue(sm.handle(Event.Ready).isEmpty())
    }

    @Test
    fun wake_givesFeedbackAndRestartsWake() {
        val sm = ready()
        assertEquals(listOf(Action.StopWake, Action.WakeFeedback, Action.StartWake), sm.handle(Event.Wake))
        assertEquals(State.WaitingWake, sm.state)
    }

    @Test
    fun wakeBeforeReady_isIgnored() {
        assertTrue(VoiceStateMachine().handle(Event.Wake).isEmpty())
    }

    @Test
    fun error_stopsWakeAndReports() {
        val sm = ready()
        assertEquals(listOf(Action.StopWake, Action.ReportError("boom")), sm.handle(Event.Error("boom")))
        assertEquals(State.Stopped, sm.state)
        // 恢复后可以重新开始
        assertEquals(listOf(Action.StartWake), sm.handle(Event.Ready))
    }

    @Test
    fun errorWhenStopped_onlyReports() {
        assertEquals(listOf(Action.ReportError("x")), VoiceStateMachine().handle(Event.Error("x")))
    }

    @Test
    fun stop_stopsWake() {
        val sm = ready()
        assertEquals(listOf(Action.StopWake), sm.handle(Event.Stop))
        assertEquals(State.Stopped, sm.state)
        assertTrue(sm.handle(Event.Stop).isEmpty())
    }
}
