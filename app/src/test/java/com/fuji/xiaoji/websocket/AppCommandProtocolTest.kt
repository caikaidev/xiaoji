package com.fuji.xiaoji.websocket

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AppCommandProtocolTest {
    private fun packet(command: String, fields: String = "", device: String = "d") =
        """{"code":0,"data":{"type":"app","equipCode":"$device","cmdType":"$command"$fields}}"""
    @Test fun `六类指令可解析且拒绝错设备和危险参数`() {
        for ((type, fields) in listOf("tts" to ",\"content\":\"你好\"", "call_up" to ",\"phone\":\"13800138000\"",
            "operate_camera" to ",\"operateType\":\"open\",\"camera\":\"left\"", "open_app" to ",\"package\":\"com.tencent.mm\"",
            "open_h5" to ",\"url\":\"https://example.com\"", "rec_sound" to ",\"status\":\"0\"")) {
            assertEquals(type, AppCommandProtocol.parse(packet(type, fields), "d", 1).type)
            assertThrows(IllegalArgumentException::class.java) { AppCommandProtocol.parse(packet(type, fields, "other"), "d", 1) }
        }
        for ((type, fields) in listOf("call_up" to ",\"phone\":\"*123#\"", "open_h5" to ",\"url\":\"javascript:alert(1)\"",
            "rec_sound" to ",\"status\":\"3\"", "open_app" to ",\"package\":\"bad/package\"")) {
            assertThrows(IllegalArgumentException::class.java) { AppCommandProtocol.parse(packet(type, fields), "d", 1) }
        }
    }

    @Test fun `打开应用只保留有内容的字符串提示语`() {
        val input = JSONObject(packet("open_app", ""","package":"com.example.maps" """))
        val data = input.getJSONObject("data")
        fun parse() = AppCommandProtocol.parse(input.toString(), "d", 1)

        assertNull(parse().missingAppMessage)
        for (empty in listOf(JSONObject.NULL, "", " \t\n　", 123, false, JSONObject())) {
            data.put("message", empty)
            val command = parse()
            assertEquals("com.example.maps", command.value)
            assertNull(command.missingAppMessage)
        }
        data.put("message", "  请先安装地图  ")
        assertEquals("请先安装地图", parse().missingAppMessage)
        data.put("cmdType", "tts").put("content", "普通播报")
        assertNull(parse().missingAppMessage)
    }

    @Test fun `摄像头方向与象限指令均可下发且硬件编号不覆盖协议编号`() {
        for (target in listOf("all", "front", "left", "right", "behind", "ch1", "ch2", "ch3", "ch4")) {
            val fields = ""","operateType":"open","camera":"$target" """
            assertEquals(target, AppCommandProtocol.parse(packet("operate_camera", fields), "d", 1).value)
        }
        val close = AppCommandProtocol.parse(packet("operate_camera", ""","operateType":"close" """), "d", 1)
        assertEquals("close", close.operation)
        assertThrows(IllegalArgumentException::class.java) {
            AppCommandProtocol.parse(packet("operate_camera", ""","operateType":"open","camera":"ch7" """), "d", 1)
        }
    }

    @Test fun `拒绝过期指令且保留关联编号`() {
        val data = ",\"content\":\"你好\",\"timestamp\":1,\"messageId\":\"m1\",\"requestId\":\"r1\""
        assertThrows(IllegalArgumentException::class.java) { AppCommandProtocol.parse(packet("tts", data), "d", 300_000) }
        val command = AppCommandProtocol.parse(packet("tts", data), "d", 2)
        assertEquals("m1", command.id)
        assertEquals("r1", command.requestId)
    }
    @Test fun `相同编号只执行一次即使切换连接`() {
        val ledger = CommandLedger()
        assertTrue(ledger.claim("a", 0))
        assertFalse(ledger.claim("a", 1))
        assertTrue(ledger.claim("b", 1))
    }
    @Test fun `旧协议没有消息编号时不能把相同内容误判为重复命令`() {
        val command = AppCommandProtocol.parse(packet("tts", ",\"content\":\"你好\""), "d", 1)
        assertFalse(command.deduplicate)
    }

    @Test fun `TTS 支持解析 listen 标志且其他指令忽略`() {
        assertFalse(AppCommandProtocol.parse(packet("tts", ",\"content\":\"你好\""), "d", 1).listen)
        assertFalse(AppCommandProtocol.parse(packet("tts", ",\"content\":\"你好\",\"listen\":false"), "d", 1).listen)
        assertTrue(AppCommandProtocol.parse(packet("tts", ",\"content\":\"是否接听\",\"listen\":true"), "d", 1).listen)
        assertTrue(AppCommandProtocol.parse(packet("tts", ",\"content\":\"是否接听\",\"listen\":\"true\""), "d", 1).listen)
        assertFalse(AppCommandProtocol.parse(packet("tts", ",\"content\":\"你好\",\"listen\":1"), "d", 1).listen)
        assertFalse(AppCommandProtocol.parse(packet("open_app", ",\"package\":\"com.tencent.mm\",\"listen\":true"), "d", 1).listen)
    }
}
