package com.fuji.xiaoji.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeTextTest {

    @Test
    fun twoKeywords_keepFileAndThresholdOrderAligned() {
        val config = "你好小集,小集小集"
        assertEquals("你好小集;nCM:900;\n小集小集;nCM:900;\n", WakeText.buildKeywordFile(config, 900))
        assertEquals("0 0:900|0 1:900", WakeText.buildThresholdParam(config, 900))
        assertTrue(WakeText.matchesKeyword(WakeText.WakeResult("你好小集", 1910), config))
        assertTrue(WakeText.matchesKeyword(WakeText.WakeResult("小集，小集", 1765), config))
        assertFalse(WakeText.matchesKeyword(WakeText.WakeResult("你好小迪", 2000), config))
        assertFalse(WakeText.matchesKeyword(WakeText.WakeResult("你好小集小集小集", 2000), config))
    }

    @Test
    fun duplicateAndEmptyEntries_doNotShiftThresholdIndexes() {
        val config = " 你好小集，\n小集小集,,你好;小集1\r\n"
        assertEquals(listOf("你好小集", "小集小集"), WakeText.parseKeywords(config))
        assertEquals("你好小集;nCM:1000;\n小集小集;nCM:1000;\n", WakeText.buildKeywordFile(config, 1000))
        assertEquals("0 0:1000|0 1:1000", WakeText.buildThresholdParam(config, 1000))
    }

    @Test
    fun singleKeywordOverride_remainsSupported() {
        assertEquals("0 0:900", WakeText.buildThresholdParam("小集小集", 900))
        assertTrue(WakeText.matchesKeyword(WakeText.WakeResult("小集小集", 1765), "小集小集"))
        assertFalse(WakeText.matchesKeyword(WakeText.WakeResult("你好小集", 1910), "小集小集"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun keywordFile_rejectsEmptyList() {
        WakeText.buildKeywordFile(" ,，123;\n", 900)
    }

    @Test(expected = IllegalArgumentException::class)
    fun thresholdParam_rejectsEmptyList() {
        WakeText.buildThresholdParam(" ,，123;\n", 900)
    }

    @Test(expected = IllegalArgumentException::class)
    fun thresholdParam_rejectsInvalidThreshold() {
        WakeText.buildThresholdParam("你好小集,小集小集", 0)
    }

    @Test
    fun keywordFile_usesIflytekFormat() {
        assertEquals("你好小集;nCM:900;\n", WakeText.buildKeywordFile("你好小集", 900))
    }

    @Test
    fun keywordFile_stripsDigitsAndSeparators() {
        assertEquals("你好小集;nCM:1000;\n", WakeText.buildKeywordFile(" 你好;小集1 ", 1000))
    }

    @Test(expected = IllegalArgumentException::class)
    fun keywordFile_rejectsInvalidThreshold() {
        WakeText.buildKeywordFile("你好小集", 0)
    }

    @Test
    fun decode_utf8AndGbk() {
        assertEquals("你好小集", WakeText.decode("你好小集".toByteArray(Charsets.UTF_8)))
        assertEquals("你好小集", WakeText.decode("你好小集".toByteArray(charset("GBK"))))
    }

    @Test
    fun decode_stopsAtNul() {
        assertEquals("你好", WakeText.decode("你好".toByteArray() + byteArrayOf(0, 65)))
    }

    @Test
    fun parseWake_readsKeywordAndScore() {
        val raw = """{"rlt":[{"istart":120,"keyword":"你好小集","ncm":1234,"ncmThresh":900}]}"""
        // 结果可能包在 rlt 数组里，也可能直接是对象
        assertEquals(WakeText.WakeResult("你好小集", 1234), WakeText.parseWake("""{"keyword":"你好小集","ncm":1234}"""))
        assertEquals(WakeText.WakeResult("你好小集", 1234, 900), WakeText.parseWake(raw))
    }

    @Test
    fun wakeGate_rejectsMissingFieldsAndLowScores() {
        assertFalse(WakeText.WakeResult("你好小集", 955).meetsThreshold(960))
        assertTrue(WakeText.WakeResult("你好小集", 960).meetsThreshold(960))
        assertTrue(WakeText.WakeResult("你好小集", 1094).meetsThreshold(1050))
        assertFalse(WakeText.WakeResult(null, 1094).meetsThreshold(960))
        assertFalse(WakeText.WakeResult("你好小集", null).meetsThreshold(960))
    }

    @Test
    fun fixedSensitivity_acceptsOnlyThreePresets() {
        assertEquals(WakeSensitivity.SENSITIVE, WakeSensitivity.fromThreshold(900))
        assertEquals(WakeSensitivity.BALANCED, WakeSensitivity.fromThreshold(960))
        assertEquals(WakeSensitivity.STRICT, WakeSensitivity.fromThreshold(1050))
        assertEquals(WakeSensitivity.BALANCED, WakeSensitivity.fromThreshold(999))
        assertEquals("0 0:1050|0 1:1050", WakeText.buildThresholdParam("你好小集,小集小集", WakeSensitivity.STRICT.threshold))
    }

    @Test
    fun parseWake_nonJson_returnsEmpty() {
        assertEquals(WakeText.WakeResult(null, null), WakeText.parseWake("func_wake_up"))
        assertEquals(WakeText.WakeResult(null, null), WakeText.parseWake("{oops"))
    }

    @Test
    fun matchesKeyword_ignoresPunctuationAndRejectsDemoWord() {
        assertTrue(WakeText.matchesKeyword(WakeText.WakeResult("你好小集", 1341), "你好小集"))
        assertTrue(WakeText.matchesKeyword(WakeText.WakeResult(" 你好，小集 ", 1341), "你好小集"))
        assertTrue(WakeText.matchesKeyword(WakeText.WakeResult(null, 1341), "你好小集"))
        assertFalse(WakeText.matchesKeyword(WakeText.WakeResult("你好小迪", 1326), "你好小集"))
    }
}

