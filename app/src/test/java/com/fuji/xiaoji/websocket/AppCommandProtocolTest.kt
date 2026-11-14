package com.fuji.xiaoji.websocket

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
    @Test fun `拒绝过期指令且保留关联编号`() {
        val data = ",\"content\":\"你好\",\"timestamp\":1,\"messageId\":\"m1\",\"requestId\":\"r1\""
        assertThrows(IllegalArgumentException::class.java) { AppCommandProtocol.parse(packet("tts", data), "d", 300_000) }
        val command = AppCommandProtocol.parse(packet("tts", data), "d", 2)
        assertEquals("m1", command.id)
        assertEquals("r1", command.requestId)
    }
    @Test fun `来电接听必须完整绑定设备会话和识别请求`() {
        val callId = "00000000-0000-4000-8000-000000000001"
        val fields = ",\"messageId\":\"m1\",\"requestId\":\"r1\",\"callSessionId\":\"$callId\""
        val command = AppCommandProtocol.parse(packet("call_answer", fields), "d", 1)
        assertEquals("call_answer", command.type)
        assertEquals("r1", command.requestId)
        assertEquals(callId, command.callSessionId)
        assertThrows(IllegalArgumentException::class.java) {
            AppCommandProtocol.parse(packet("call_answer", ",\"requestId\":\"r1\",\"callSessionId\":\"$callId\""), "d", 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AppCommandProtocol.parse(packet("call_answer", ",\"messageId\":\"m1\",\"callSessionId\":\"$callId\""), "d", 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AppCommandProtocol.parse(packet("call_answer", ",\"messageId\":\"m1\",\"requestId\":\"r1\""), "d", 1)
        }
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
}
