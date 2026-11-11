package com.fuji.xiaoji.websocket

import org.junit.Assert.*
import org.junit.Test

class ServerPacketCodecTest {
    private val key = "0123456789abcdeffedcba9876543210"
    @Test fun `密文模式可与 SM4 互通且拒绝明文降级`() {
        val codec = ServerPacketCodec("sm4", key)
        val plain = """{"code":0,"content":"你好"}"""
        assertEquals(plain, Sm4.decryptEcbHex(key, codec.encode(plain)))
        assertEquals(plain, codec.decode(Sm4.encryptEcbHex(key, plain)))
        assertThrows(IllegalArgumentException::class.java) { codec.decode(plain) }
    }
    @Test fun `JSON 模式显式保留明文且错误配置不能静默回退`() {
        assertEquals("{}", ServerPacketCodec("json", "").encode("{}"))
        assertThrows(IllegalArgumentException::class.java) { ServerPacketCodec("sm4", "").encode("{}") }
        assertThrows(IllegalArgumentException::class.java) { ServerPacketCodec("unknown", key).encode("{}") }
    }
    @Test fun `关闭 WS 加密时无需密钥且双向保持明文`() {
        val codec = ServerPacketCodec.webSocket(key = "", encrypted = false)
        val packet = """{"code":0,"data":{"cmdType":"tts","content":"测试"}}"""
        assertEquals(packet, codec.encode(packet))
        assertEquals(packet, codec.decode(packet))
        assertThrows(IllegalArgumentException::class.java) {
            ServerPacketCodec.webSocket(key = "", encrypted = true).encode(packet)
        }
    }
    @Test fun `测试阶段 WS 默认明文且不要求密钥`() {
        val codec = ServerPacketCodec.webSocket(key = "")
        assertEquals("{}", codec.encode("{}"))
        assertEquals("{}", codec.decode("{}"))
    }
}
