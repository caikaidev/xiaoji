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
}
