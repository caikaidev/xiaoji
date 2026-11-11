package com.fuji.xiaoji.websocket

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AppTtsCommandTest {
    private fun packet() = JSONObject("""{"code":0,"data":{"type":"app","equipCode":"device","cmdType":"tts","content":"  测试播报  "}}""")
    @Test fun `提取真实 app 播报文本`() {
        assertEquals("测试播报", AppTtsCommand.content(packet().toString(), "device"))
    }
    @Test fun `错设备非 app 业务失败与无效文本均不播报`() {
        assertNull(AppTtsCommand.content(packet().toString(), "other"))
        for ((key, value) in listOf("type" to "h5", "cmdType" to "call_up", "content" to " ", "content" to "a".repeat(1001), "content" to 123)) {
            val packet = packet()
            packet.getJSONObject("data").put(key, value)
            assertNull(AppTtsCommand.content(packet.toString(), "device"))
        }
        assertNull(AppTtsCommand.content(packet().put("code", 1).toString(), "device"))
        assertNull(AppTtsCommand.content("无效报文", "device"))
    }
}
