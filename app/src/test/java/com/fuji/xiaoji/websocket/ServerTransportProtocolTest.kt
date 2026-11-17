package com.fuji.xiaoji.websocket

import com.fuji.xiaoji.diagnostics.ServerLogClient
import com.fuji.xiaoji.update.ServerVersionClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** 使用生产默认构造，保证配置了 WS 密钥也不会把 HTTP 加密。 */
class ServerTransportProtocolTest {
    @Test fun `登录识别更新日志所有 HTTP 默认发送明文 JSON`() = runBlocking {
        MockWebServer().use { server ->
            val base = server.url("/").toString()
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"user":{"token":"test-token"}}}"""))
            assertEquals("test-token", ServerLoginClient(OkHttpClient()).login(
                base, "d", username = "protocol-user", password = "protocol-password",
            ))
            val login = server.takeRequest()
            assertTrue(login.getHeader("Content-Type")!!.startsWith("application/json"))
            val loginBody = JSONObject(login.body.readUtf8())
            assertEquals("d", loginBody.getString("equipCode"))
            assertEquals("protocol-user", loginBody.getString("username"))
            assertEquals("protocol-password", loginBody.getString("password"))
            server.enqueue(MockResponse().setBody("""{"code":0}"""))
            ServerSttClient().submitCancellable(base, "d", "1", "测试", "r1")
            val stt = server.takeRequest()
            assertTrue(stt.getHeader("Content-Type")!!.startsWith("application/json"))
            val sttBody = JSONObject(stt.body.readUtf8())
            assertEquals("测试", sttBody.getString("content"))
            assertFalse(sttBody.has("requestId"))
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"versionCode":2,"url":"https://example.com/app.apk"}}"""))
            assertEquals(2L, ServerVersionClient().check(base, "d", "1", 1)!!.versionCode)
            assertEquals("d", JSONObject(server.takeRequest().body.readUtf8()).getString("equipCode"))
            val logs = ServerLogClient(base, "d", "1")
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"upload":"1"}}"""))
            assertTrue(logs.checkUpload())
            assertEquals("d", JSONObject(server.takeRequest().body.readUtf8()).getString("equipCode"))
            val file = File.createTempFile("xiaoji-test", ".zip")
            try {
                file.writeText("日志快照")
                server.enqueue(MockResponse().setBody("""{"code":0}"""))
                logs.upload(file)
                val multipart = server.takeRequest().body.readUtf8()
                val metadata = multipart.substringAfter("name=\"data\"").substringAfter("\r\n\r\n").substringBefore("\r\n")
                assertEquals("d", JSONObject(metadata).getString("equipCode"))
                assertTrue(multipart.contains("name=\"file\""))
            } finally { file.delete() }
        }
    }
    @Test fun `WS 使用 SM4 且拒绝明文回退`() {
        val key = "0123456789abcdeffedcba9876543210"
        val codec = ServerPacketCodec.webSocket(key, encrypted = true)
        val packet = """{"code":0,"data":{"cmdType":"keep_alived"}}"""
        assertEquals(packet, Sm4.decryptEcbHex(key, codec.encode(packet)))
        assertEquals(packet, codec.decode(Sm4.encryptEcbHex(key, packet)))
        assertThrows(IllegalArgumentException::class.java) { codec.decode(packet) }
    }
}
