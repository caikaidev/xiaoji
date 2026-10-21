package com.fuji.xiaoji.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeTextTest {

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
        assertEquals(WakeText.WakeResult("你好小集", 1234), WakeText.parseWake(raw))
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
