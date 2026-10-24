package com.fuji.xiaoji.voice

import org.junit.Assert.*
import org.junit.Test

class RoutingVoiceQueryHandlerTest {
    @Test fun addressSelectsOneBackendAndFailureNeverFallsBack() {
        var configured = false
        var serverCalls = 0
        var fallbackCalls = 0
        val handler = RoutingVoiceQueryHandler({ configured },
            VoiceQueryHandler { _, reply -> serverCalls++; reply(VoiceAnswer("连接失败")) },
            VoiceQueryHandler { _, reply -> fallbackCalls++; reply(VoiceAnswer("Gemini")) })
        handler.onQuery("one") { assertEquals("Gemini", it.text) }
        configured = true
        handler.onQuery("two") { assertEquals("连接失败", it.text) }
        assertEquals(1, serverCalls)
        assertEquals(1, fallbackCalls)
        configured = false
        handler.onQuery("three") {}
        assertEquals(2, fallbackCalls)
    }

    @Test fun cancelAndNewQueryInvalidatePendingServerWork() {
        var cancellations = 0
        val server = object : VoiceQueryHandler {
            override fun onQuery(text: String, respond: (VoiceAnswer) -> Unit) {}
            override fun cancelPending() { cancellations++ }
        }
        val handler = RoutingVoiceQueryHandler({ true }, server, VoiceQueryHandler { _, _ -> })
        handler.onQuery("one") {}
        handler.onQuery("two") {}
        handler.cancelPending()
        assertEquals(3, cancellations)
    }
}
