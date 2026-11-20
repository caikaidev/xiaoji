package com.fuji.xiaoji.websocket

import org.junit.Assert.*
import org.junit.Test

class DownlinkDiagnosticsTest {
    @Test fun `真实和模拟 app 指令共用分类且不会执行或泄露正文`() {
        val text = """{"code":0,"token":"secret","data":{"type":"app","cmdType":"tts","content":"私密正文"}}"""
        val real = DownlinkDiagnostics.inspect(text, false, 7)
        val mock = DownlinkDiagnostics.inspect(text, true, 7)
        assertEquals("真实 WS", real.getString("source"))
        assertEquals("本地模拟", mock.getString("source"))
        assertEquals(real.getString("outcome"), mock.getString("outcome"))
        assertEquals("tts", real.getString("cmdType"))
        assertFalse(real.getBoolean("executed"))
        assertFalse(real.toString().contains("secret"))
        assertFalse(real.toString().contains("私密正文"))
    }

    @Test fun `非 app 失败业务状态和未知编码不能标记为有效指令`() {
        for (text in listOf(
            """{"code":0,"data":{"type":"h5","cmdType":"tts"}}""",
            """{"code":1,"data":{"type":"app","cmdType":"tts"}}""",
            """{"data":{"type":"app","cmdType":"tts"}}""",
            """{"code":0,"data":{"type":"app"}}""", "密文", "a".repeat(32_769)
        )) {
            val result = DownlinkDiagnostics.inspect(text, true, 0)
            assertFalse(result.getString("outcome").contains("待接入执行"))
            assertFalse(result.getBoolean("executed"))
        }
    }

    @Test fun `字段诊断区分类型和缺失且不暴露参数`() {
        val result = DownlinkDiagnostics.inspect(
            """{"code":0,"data":{"type":"app","cmdType":"call_up","phone":13800000000,"equipCode":"private-device",
                "requestId":null,"timestamp":1795000000,"token":"private-token"}}""", false, 7,
        )
        val fields = result.getJSONObject("fieldTypes")
        assertEquals("number", fields.getString("phone"))
        assertEquals("string", fields.getString("equipCode"))
        assertEquals("null", fields.getString("requestId"))
        assertEquals("missing", fields.getString("messageId"))
        assertEquals(1795000000L, result.getLong("commandTimestamp"))
        assertFalse(result.toString().contains("13800000000"))
        assertFalse(result.toString().contains("private-device"))
        assertFalse(result.toString().contains("private-token"))
    }
}
