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
}
