package com.fuji.xiaoji.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandTest {

    private val catalog = CommandCatalog.DEFAULT

    @Test
    fun launchApp_byNameAndAlias() {
        val byName = Command.parse("""{"action":"launch_app","target":"高德地图","say":"好的"}""", catalog)
        assertEquals("com.autonavi.minimap", (byName as Command.LaunchApp).app.packages.first())
        assertEquals("好的", byName.say)

        val byAlias = Command.parse("""{"action":"launch_app","target":"高德"}""", catalog)
        assertEquals("高德地图", (byAlias as Command.LaunchApp).app.name)
        assertEquals("正在打开高德地图", byAlias.say)
    }

    @Test
    fun launchApp_notInWhitelist_becomesReply() {
        val command = Command.parse("""{"action":"launch_app","target":"com.evil.app","say":"正在打开"}""", catalog)
        assertEquals(Command.Reply("暂不支持打开com.evil.app"), command)
    }

    @Test
    fun openWeb_mapsNameToUrl() {
        val command = Command.parse("""{"action":"open_web","target":"百度","say":"正在打开百度"}""", catalog)
        assertEquals("https://m.baidu.com", (command as Command.OpenWeb).page.url)
    }

    @Test
    fun openWeb_unknownPage_becomesReply() {
        val command = Command.parse("""{"action":"open_web","target":"https://example.com"}""", catalog)
        assertTrue(command is Command.Reply)
    }

    @Test
    fun call_byContactOrNumber() {
        val byName = Command.parse("""{"action":"call","target":"张三","number":"","say":"正在呼叫张三"}""", catalog)
        assertEquals(Command.Call("张三", "", "正在呼叫张三"), byName)

        val byNumber = Command.parse("""{"action":"call","number":"138 0013-8000","say":""}""", catalog)
        assertEquals(Command.Call("", "13800138000", "正在呼叫13800138000"), byNumber)
    }

    @Test
    fun call_withoutTarget_asksWho() {
        val command = Command.parse("""{"action":"call","say":""}""", catalog)
        assertEquals(Command.Reply("要打给谁？"), command)
    }

    @Test
    fun reply_andInvalidOutput() {
        assertEquals(Command.Reply("你好"), Command.parse("""{"action":"reply","say":"你好"}""", catalog))
        assertEquals(Command.Reply(Command.CANNOT_UNDERSTAND), Command.parse("不是 JSON", catalog))
        assertEquals(Command.Reply(Command.CANNOT_UNDERSTAND), Command.parse("""{"action":"delete_all"}""", catalog))
    }

    @Test
    fun stripsCodeFence() {
        val command = Command.parse("```json\n{\"action\":\"reply\",\"say\":\"好\"}\n```", catalog)
        assertEquals(Command.Reply("好"), command)
    }

    @Test
    fun normalizeNumber() {
        assertEquals("+8613800138000", Command.normalizeNumber(" +86 138-0013-8000 "))
        assertEquals("", Command.normalizeNumber("张三"))
    }

    @Test
    fun promptListsWhitelist() {
        val prompt = CommandPrompt.system(catalog)
        catalog.apps.forEach { assertTrue(it.name, prompt.contains(it.name)) }
        catalog.webPages.forEach { assertTrue(it.name, prompt.contains(it.name)) }
        assertTrue(prompt.contains("\"action\":\"launch_app\""))
    }
}
