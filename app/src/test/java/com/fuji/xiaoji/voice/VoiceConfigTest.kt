package com.fuji.xiaoji.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceConfigTest {

    @Test
    fun mask_keepsOnlyEdgesAndLength() {
        assertEquals("2f2e…614f（长度 32）", VoiceConfig.mask("2f2e6a0d6a66f41ad4b0ddc39c96614f"))
    }

    @Test
    fun mask_hidesShortAndEmptyValues() {
        assertEquals("******（长度 6）", VoiceConfig.mask("abcdef"))
        assertEquals("（空）", VoiceConfig.mask(""))
    }

    @Test
    fun clean_stripsWhitespaceAndQuotes() {
        assertEquals("f5f7e706", VoiceConfig.clean(" f5f7e706\n"))
        assertEquals("f5f7e706", VoiceConfig.clean("\"f5f7e706\""))
        assertEquals("f5f7e706", VoiceConfig.clean("'f5f7e706'"))
    }

    @Test
    fun debugSummary_neverContainsFullSecrets() {
        val key = "2f2e6a0d6a66f41ad4b0ddc39c96614f"
        val secret = "NGVmOTUxY2Y2ZTUxZWVkOGQ5YzM2ODg2"
        val summary = VoiceConfig("f5f7e706", key, secret, "e867a88f2", "e75f07b62", "你好小集", 900).debugSummary()
        assertTrue(summary.contains("f5f7e706"))
        assertFalse(summary.contains(key))
        assertFalse(summary.contains(secret))
    }
}
