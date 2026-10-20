package com.fuji.xiaoji.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCommandsTest {

    @Test
    fun phrases_containFixedAndExpandedApps() {
        val phrases = VoiceCommands.phrases(apps = listOf("微信"))
        assertTrue("导航回家" in phrases)
        assertTrue("打开微信" in phrases)
        assertTrue("启动微信" in phrases)
        assertEquals(phrases.size, phrases.toSet().size)
    }

    @Test
    fun phrases_expandContacts_andDropInvalidCharacters() {
        val phrases = VoiceCommands.phrases(apps = emptyList(), contacts = listOf("张三", "李|四1", " "))
        assertTrue("打电话给张三" in phrases)
        assertTrue("给张三打电话" in phrases)
        assertTrue("呼叫李四" in phrases)
        assertFalse(phrases.any { it.contains('|') || it.any(Char::isDigit) })
    }

    @Test
    fun buildFsa_matchesIflytekSampleFormat() {
        val fsa = VoiceCommands.buildFsa(listOf("打开空调", "关闭空调"))
        assertEquals("#FSA 1.0;\r\n0\t1\t<esr>\r\n;\r\n<esr>:打开空调|关闭空调;\r\n", fsa)
    }

    @Test(expected = IllegalArgumentException::class)
    fun buildFsa_rejectsEmpty() {
        VoiceCommands.buildFsa(emptyList())
    }

    @Test
    fun match_ignoresPunctuationAndSpaces() {
        assertEquals(VoiceCommand.Fixed("nav_home", "导航回家"), VoiceCommands.match(" 导航回家。"))
        assertEquals(VoiceCommand.OpenApp("微信", "启动微信"), VoiceCommands.match("启动 微信！"))
        assertEquals(
            VoiceCommand.Call("张三", "给张三打电话"),
            VoiceCommands.match("给张三打电话", contacts = listOf("张三")),
        )
    }

    @Test
    fun match_unknownOrEmpty_returnsNull() {
        assertNull(VoiceCommands.match(""))
        assertNull(VoiceCommands.match("今天天气怎么样"))
        assertNull(VoiceCommands.match("打电话给王五", contacts = listOf("张三")))
    }

    @Test
    fun keywordFile_usesIflytekFormat() {
        assertEquals("你好小集;nCM:900;\n", VoiceCommands.buildKeywordFile("你好小集", 900))
    }

    @Test
    fun keywordFile_stripsDigitsAndSeparators() {
        assertEquals("你好小集;nCM:1000;\n", VoiceCommands.buildKeywordFile(" 你好;小集1 ", 1000))
    }

    @Test(expected = IllegalArgumentException::class)
    fun keywordFile_rejectsInvalidThreshold() {
        VoiceCommands.buildKeywordFile("你好小集", 0)
    }
}
