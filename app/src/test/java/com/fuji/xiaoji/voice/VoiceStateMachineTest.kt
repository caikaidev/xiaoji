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
    fun wake_stopsWake_givesFeedback_andListens() {
        val sm = ready()
        val actions = sm.handle(Event.Wake, listenTimeoutMs = 5000)
        assertEquals(listOf(Action.StopWake, Action.WakeFeedback, Action.StartListen(1, 5000)), actions)
        assertEquals(State.Listening(1), sm.state)
    }

    @Test
    fun wakeWhileListening_isIgnored() {
        val sm = ready()
        sm.handle(Event.Wake)
        assertTrue(sm.handle(Event.Wake).isEmpty())
        assertEquals(State.Listening(1), sm.state)
    }

    @Test
    fun recognized_deliversAndReturnsToWake() {
        val sm = ready()
        sm.handle(Event.Wake)
        assertEquals(
            listOf(Action.StopListen, Action.Deliver("导航回家"), Action.StartWake),
            sm.handle(Event.Recognized(1, "导航回家")),
        )
        assertEquals(State.WaitingWake, sm.state)
    }

    @Test
    fun timeoutAndNoResult_returnToWakeWithoutDelivering() {
        val sm = ready()
        sm.handle(Event.Wake)
        assertEquals(listOf(Action.StopListen, Action.StartWake), sm.handle(Event.Timeout(1)))
        sm.handle(Event.Wake)
        assertEquals(listOf(Action.StopListen, Action.StartWake), sm.handle(Event.NoResult(2)))
    }

    @Test
    fun staleSessionEvents_areIgnored() {
        val sm = ready()
        sm.handle(Event.Wake)
        sm.handle(Event.Recognized(1, "取消"))
        sm.handle(Event.Wake) // session 2
        assertTrue(sm.handle(Event.Timeout(1)).isEmpty())
        assertTrue(sm.handle(Event.Recognized(1, "迟到的结果")).isEmpty())
        assertEquals(State.Listening(2), sm.state)
    }

    @Test
    fun error_stopsCurrentSessionAndReports() {
        val sm = ready()
        sm.handle(Event.Wake)
        assertEquals(listOf(Action.StopListen, Action.ReportError("boom")), sm.handle(Event.Error("boom")))
        assertEquals(State.Stopped, sm.state)
        assertEquals(listOf(Action.StartWake), sm.handle(Event.Ready))
    }

    @Test
    fun stop_fromEachState() {
        val sm = VoiceStateMachine()
        assertTrue(sm.handle(Event.Stop).isEmpty())
        sm.handle(Event.Ready)
        assertEquals(listOf(Action.StopWake), sm.handle(Event.Stop))
        sm.handle(Event.Ready)
        sm.handle(Event.Wake)
        assertEquals(listOf(Action.StopListen), sm.handle(Event.Stop))
        assertEquals(State.Stopped, sm.state)
    }
}
