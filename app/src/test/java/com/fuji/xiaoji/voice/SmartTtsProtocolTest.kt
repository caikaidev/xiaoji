package com.fuji.xiaoji.voice

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class SmartTtsProtocolTest {
    @Test fun `请求完整中文且音频格式匹配播放端`() {
        val request = SmartTtsProtocol.request("app", "voice", "你好，测试成功！")
        assertEquals(2, request.getJSONObject("header").getInt("status"))
        val tts = request.getJSONObject("parameter").getJSONObject("tts")
        assertEquals(50, tts.getInt("speed"))
        assertEquals(16000, tts.getJSONObject("audio").getInt("sample_rate"))
        assertEquals("raw", tts.getJSONObject("audio").getString("encoding"))
        val encoded = request.getJSONObject("payload").getJSONObject("text").getString("text")
        assertEquals("你好，测试成功！", String(Base64.getDecoder().decode(encoded), Charsets.UTF_8))
    }
    @Test fun `音频片段结束不等于整个会话结束`() {
        val frame = SmartTtsProtocol.response("""{"header":{"code":0,"status":1},"payload":{"audio":{"status":2,"audio":"AQI="}}}""")
        assertFalse(frame.finished)
        assertArrayEquals(byteArrayOf(1, 2), frame.audio)
        assertTrue(SmartTtsProtocol.response("""{"header":{"code":0,"status":2}}""").finished)
    }
    @Test fun `保留服务端授权失败码`() {
        assertEquals(11200, SmartTtsProtocol.response("""{"header":{"code":11200,"message":"未授权"}}""").code)
    }
    @Test(expected = IllegalArgumentException::class) fun `拒绝错误采样率以免变速播放`() {
        SmartTtsProtocol.response("""{"header":{"code":0,"status":1},"payload":{"audio":{"sample_rate":24000,"audio":"AQI="}}}""")
    }
}
