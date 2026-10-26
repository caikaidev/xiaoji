package com.fuji.xiaoji.voice

import org.junit.Assert.*
import org.junit.Test

class VoiceRecognitionEventsTest {
    @Test fun observationsDoNotReplaceOrDuplicateNativeHandling() {
        var handled = 0
        var replied = 0
        val forwarding = VoiceRecognitionEvents.forwardingTo(VoiceQueryHandler { text, respond ->
            handled++
            respond(VoiceAnswer(text))
        })
        forwarding.onQuery("打开摄像头") { replied++ }
        val first = VoiceRecognitionEvents.latest!!
        forwarding.onQuery("打开摄像头") { replied++ }
        val second = VoiceRecognitionEvents.latest!!
        assertEquals(2, handled)
        assertEquals(2, replied)
        assertEquals(first.text, second.text)
        assertNotEquals(first.id, second.id)
    }

    @Test fun observationDoesNotBlockServerAndCancellationReachesDelegate() {
        var calls = 0
        var cancelled = false
        val handler = VoiceRecognitionEvents.forwardingTo(object : VoiceQueryHandler {
            override fun onQuery(text: String, respond: (VoiceAnswer) -> Unit) {
                calls++
                assertEquals("你好", text)
                respond(VoiceAnswer("服务器回复"))
            }
            override fun cancelPending() { cancelled = true }
        })
        handler.onQuery("你好") { assertEquals("服务器回复", it.text) }
        assertEquals(1, calls)
        assertEquals("你好", VoiceRecognitionEvents.latest?.text)
        handler.cancelPending()
        assertTrue(cancelled)
    }
}
