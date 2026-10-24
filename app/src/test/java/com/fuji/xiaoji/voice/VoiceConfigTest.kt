package com.fuji.xiaoji.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceConfigTest {

    @Test
    fun keywordLabel_followsConfiguredWords() {
        val config = VoiceConfig("a", "k", "s", "e867a88f2", "你好小集,小集小集", 900)
        assertEquals("“你好小集”或“小集小集”", config.keywordLabel)
        assertTrue(config.debugSummary().contains("唤醒词：“你好小集”或“小集小集”，门限 900"))
        assertEquals("“小集小集”", config.copy(keyword = "小集小集").keywordLabel)
        assertEquals("（未配置）", config.copy(keyword = "").keywordLabel)
    }

    @Test
    fun mask_keepsOnlyEdgesAndLength() {
        assertEquals("0123…cdef（长度 32）", VoiceConfig.mask("0123456789abcdef0123456789abcdef"))
    }

    @Test
    fun mask_hidesShortAndEmptyValues() {
        assertEquals("******（长度 6）", VoiceConfig.mask("abcdef"))
        assertEquals("（空）", VoiceConfig.mask(""))
    }

    @Test
    fun clean_stripsWhitespaceAndQuotes() {
        assertEquals("a1b2c3d4", VoiceConfig.clean(" a1b2c3d4\n"))
        assertEquals("a1b2c3d4", VoiceConfig.clean("\"a1b2c3d4\""))
        assertEquals("a1b2c3d4", VoiceConfig.clean("'a1b2c3d4'"))
    }

    @Test
    fun debugSummary_neverContainsFullSecrets() {
        val key = "0123456789abcdef0123456789abcdef"
        val secret = "U2VjcmV0U2VjcmV0U2VjcmV0U2VjcmV0"
        val summary = VoiceConfig("a1b2c3d4", key, secret, "e867a88f2", "你好小集", 900).debugSummary()
        assertTrue(summary.contains("a1b2c3d4"))
        assertFalse(summary.contains(key))
        assertFalse(summary.contains(secret))
    }

    @Test
    fun debugSummary_showsReplyOffWhenBlank() {
        val config = VoiceConfig("a1b2c3d4", "k", "s", "e867a88f2", "你好小集", 900)
        assertTrue(config.debugSummary().contains("回应：关闭"))
        assertTrue(config.copy(replyText = "在呢").debugSummary().contains("回应：在呢"))
    }
}

