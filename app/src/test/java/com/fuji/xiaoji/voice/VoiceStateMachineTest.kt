package com.fuji.xiaoji.voice

import com.fuji.xiaoji.voice.VoiceStateMachine.Action
import com.fuji.xiaoji.voice.VoiceStateMachine.Event
import com.fuji.xiaoji.voice.VoiceStateMachine.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceStateMachineTest {

    private fun ready() = VoiceStateMachine().apply { handle(Event.Ready) }

    private fun listening(): VoiceStateMachine = ready().apply {
        handle(Event.Wake)
        handle(Event.ReplyDone(1), listenTimeoutMs = 5000)
    }

    @Test
    fun ready_startsWakeOnce() {
        val sm = VoiceStateMachine()
        assertEquals(listOf(Action.StartWake), sm.handle(Event.Ready))
        assertEquals(State.WaitingWake, sm.state)
        assertTrue(sm.handle(Event.Ready).isEmpty())
    }

    @Test
    fun wake_showsPanelAndReplies() {
        val sm = ready()
        assertEquals(listOf(Action.StopWake, Action.ShowPanel(1), Action.PlayReply(1)), sm.handle(Event.Wake))
        assertEquals(State.Replying(1), sm.state)
        assertTrue("回应期间再次唤醒被忽略", sm.handle(Event.Wake).isEmpty())
    }

    @Test
    fun replyDone_startsListening() {
        val sm = ready()
        sm.handle(Event.Wake)
        assertEquals(listOf(Action.StartListen(1, 5000)), sm.handle(Event.ReplyDone(1), listenTimeoutMs = 5000))
        assertEquals(State.Listening(1), sm.state)
    }

    @Test
    fun partialAndFinal_deliverTextAndReturnToWake() {
        val sm = listening()
        assertEquals(listOf(Action.ShowPartial("打开")), sm.handle(Event.Partial(1, "打开")))
        assertEquals(
            listOf(Action.StopListen, Action.Finish("打开导航", null), Action.StartWake),
            sm.handle(Event.Final(1, " 打开导航 ")),
        )
        assertEquals(State.WaitingWake, sm.state)
    }

    @Test
    fun emptyFinal_finishesWithoutText() {
        val sm = listening()
        assertEquals(listOf(Action.StopListen, Action.Finish(null, null), Action.StartWake), sm.handle(Event.Final(1, "")))
    }

    @Test
    fun timeout_endsInputButKeepsListening() {
        val sm = listening()
        assertEquals(listOf(Action.EndListenInput), sm.handle(Event.ListenTimeout(1)))
        assertEquals(State.Listening(1), sm.state)
    }

    @Test
    fun listenError_finishesRoundAndKeepsWake() {
        val sm = listening()
        assertEquals(
            listOf(Action.StopListen, Action.Finish(null, "听写失败"), Action.StartWake),
            sm.handle(Event.ListenError(1, "听写失败")),
        )
        assertEquals(State.WaitingWake, sm.state)
    }

    @Test
    fun replyFailure_canFinishRoundToo() {
        val sm = ready()
        sm.handle(Event.Wake)
        assertEquals(
            listOf(Action.StopListen, Action.Finish(null, "x"), Action.StartWake),
            sm.handle(Event.ListenError(1, "x")),
        )
    }

    @Test
    fun staleSessionEvents_areIgnored() {
        val sm = listening()
        sm.handle(Event.Final(1, "好"))
        sm.handle(Event.Wake)
        sm.handle(Event.ReplyDone(2))
        assertTrue(sm.handle(Event.Partial(1, "旧")).isEmpty())
        assertTrue(sm.handle(Event.Final(1, "旧")).isEmpty())
        assertTrue(sm.handle(Event.ListenTimeout(1)).isEmpty())
        assertEquals(State.Listening(2), sm.state)
    }

    @Test
    fun cancel_closesPanelAndResumesWake() {
        val sm = listening()
        assertEquals(listOf(Action.StopListen, Action.ClosePanel, Action.StartWake), sm.handle(Event.Cancel))
        assertEquals(State.WaitingWake, sm.state)
        assertTrue(sm.handle(Event.Cancel).isEmpty())
    }

    @Test
    fun error_stopsEverythingAndReports() {
        val sm = listening()
        assertEquals(
            listOf(Action.StopListen, Action.ClosePanel, Action.ReportError("boom")),
            sm.handle(Event.Error("boom")),
        )
        assertEquals(State.Stopped, sm.state)
        assertEquals(listOf(Action.StartWake), sm.handle(Event.Ready))
    }

    @Test
    fun errorWhileWaiting_stopsWake() {
        val sm = ready()
        assertEquals(listOf(Action.StopWake, Action.ReportError("x")), sm.handle(Event.Error("x")))
    }

    @Test
    fun stop_fromEachState() {
        assertTrue(VoiceStateMachine().handle(Event.Stop).isEmpty())
        assertEquals(listOf(Action.StopWake), ready().handle(Event.Stop))
        assertEquals(listOf(Action.StopListen, Action.ClosePanel), listening().handle(Event.Stop))
    }
}
