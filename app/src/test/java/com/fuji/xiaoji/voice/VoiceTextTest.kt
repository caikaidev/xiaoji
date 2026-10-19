package com.fuji.xiaoji.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceTextTest {

    @Test
    fun decode_utf8() {
        assertEquals("打开微信", VoiceText.decode("打开微信".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun decode_gbkFallback() {
        assertEquals("打开微信", VoiceText.decode("打开微信".toByteArray(charset("GBK"))))
    }

    @Test
    fun decode_stopsAtNul() {
        assertEquals("取消", VoiceText.decode("取消".toByteArray() + byteArrayOf(0, 65, 66)))
    }

    @Test
    fun extractSentence_plainText() {
        assertEquals("导航回家", VoiceText.extractSentence(" 导航回家 "))
        assertEquals("", VoiceText.extractSentence("  "))
    }

    @Test
    fun extractSentence_readableJson() {
        val json = """{"sc":82,"ws":[{"w":"打开","sc":80},{"w":"微信","sc":85}]}"""
        assertEquals("打开微信", VoiceText.extractSentence(json))
        assertEquals(82, VoiceText.extractScore(json))
    }

    @Test
    fun extractSentence_brokenJson_returnsEmpty() {
        assertEquals("", VoiceText.extractSentence("{oops"))
        assertNull(VoiceText.extractScore("导航回家"))
    }
}
