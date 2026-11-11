package com.fuji.xiaoji.websocket

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class VoiceRequestTrackerTest {
    @Test fun `下发早于 HTTP 返回不会丢失关联也不会被提交状态覆盖`() = runTest {
        val tracker = VoiceRequestTracker()
        tracker.begin("r")
        tracker.received("r", "m")
        tracker.submitted("r")
        assertEquals("m", tracker.awaitReceipt("r"))
        tracker.finished("r", "播放完成", true)
        assertEquals("completed", tracker.records.value.single().stage)
    }
    @Test fun `取消和超时后的迟到指令不能执行且未知关联不冒充本轮`() {
        val tracker = VoiceRequestTracker()
        tracker.begin("r")
        tracker.cancel("r", "timeout")
        assertFalse(tracker.canExecute("r"))
        assertTrue(tracker.canExecute(null))
        tracker.received("other", "m")
        assertEquals("timeout", tracker.records.value.single().stage)
    }
    @Test fun `主动取消能撤回已接受指令但自动收起不会撤回`() {
        val tracker = VoiceRequestTracker()
        tracker.begin("r")
        tracker.received("r", "m")
        tracker.cancel("r")
        assertTrue(tracker.canExecute("r"))
        tracker.cancel("r", includeReceived = true)
        assertFalse(tracker.canExecute("r"))
    }
}
