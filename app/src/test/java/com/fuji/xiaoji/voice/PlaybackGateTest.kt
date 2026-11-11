package com.fuji.xiaoji.voice

import org.junit.Assert.*
import org.junit.Test

class PlaybackGateTest {
    @Test fun `听写和回应期间不能取得播放权旧释放不影响新播放`() {
        val gate = PlaybackGate()
        assertFalse(gate.acquire(1, VoiceStateMachine.State.Listening(1)))
        assertFalse(gate.acquire(1, VoiceStateMachine.State.Replying(1)))
        assertTrue(gate.acquire(1, VoiceStateMachine.State.WaitingWake))
        assertTrue(gate.busy)
        assertFalse(gate.acquire(2, VoiceStateMachine.State.WaitingWake))
        assertFalse(gate.release(2))
        assertTrue(gate.release(1))
        assertTrue(gate.acquire(2, VoiceStateMachine.State.Holding(1)))
        assertFalse(gate.release(1))
        assertTrue(gate.busy)
    }
}
