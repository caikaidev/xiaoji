package com.fuji.xiaoji.phone

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ServerIncomingCallClientTest {
    @Test
    fun `只上报设备号与号码且车机播报不会开启手机监听`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody(
                    """{"code":0,"msg":"success","data":{"type":"app","equipCode":"vehicle","cmdType":"tts","timestamp":123456789,"content":"语音播报内容","listen":true}}""",
                ),
            )
            val decision = ServerIncomingCallClient(OkHttpClient()).reportCancellable(
                baseUrl = server.url("/gateway/").toString(),
                equipCode = "driver-uuid-1",
                phone = "13800138000",
            )
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/gateway/app-api/app/phone-call/incoming", request.path)
            assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
            val body = JSONObject(request.body.readUtf8())
            assertEquals(2, body.length())
            assertEquals("driver-uuid-1", body.getString("equipCode"))
            assertEquals("13800138000", body.getString("phone"))
            assertTrue(decision.vehicleTts)
            assertFalse(decision.enableAnswer)
            assertFalse(decision.listen)
            assertNull(decision.announcement)
        }
    }

    @Test
    fun `后端未开启或空数据时默认不接管私人来电`() {
        for (response in listOf(
            """{"code":0,"data":null}""",
            """{"code":0}""",
            """{"code":0,"data":{}}""",
            """{"code":0,"data":{"enableAnswer":false}}""",
            """{"code":0,"data":{"voiceAnswer":"0"}}""",
        )) {
            val decision = ServerIncomingCallClient.parse(response)
            assertFalse(response, decision.enableAnswer)
            assertFalse(response, decision.listen)
            assertNull(response, decision.announcement)
        }
    }

    @Test
    fun `兼容不同开关字段名与字符串布尔表示`() {
        assertTrue(ServerIncomingCallClient.parse("""{"code":0,"data":{"voiceAnswer":true}}""").enableAnswer)
        assertTrue(ServerIncomingCallClient.parse("""{"code":0,"data":{"answerEnabled":"1"}}""").enableAnswer)
        assertTrue(ServerIncomingCallClient.parse("""{"code":0,"data":{"enabled":1}}""").enableAnswer)
        val listenOnly = ServerIncomingCallClient.parse("""{"code":0,"data":{"listen":true}}""")
        assertFalse(listenOnly.enableAnswer)
        assertTrue(listenOnly.listen)
    }

    @Test
    fun `无号码时不发送请求`() {
        MockWebServer().use { server ->
            val base = server.url("/").toString()
            assertThrows(IllegalArgumentException::class.java) {
                ServerIncomingCallClient().report(base, "device-1", null)
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun `拒绝 HTTP 失败、业务失败及格式错误`() {
        MockWebServer().use { server ->
            for ((code, body) in listOf(
                500 to """{"code":0,"data":{"enableAnswer":true}}""",
                200 to """{"code":1,"msg":"error","data":{"enableAnswer":true}}""",
                200 to "not-json",
                200 to """{"code":0,"data":"invalid"}""",
            )) {
                server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                assertThrows(IOException::class.java) {
                    ServerIncomingCallClient(OkHttpClient())
                        .report(server.url("/").toString(), "device-1", "13800138000")
                }
            }
        }
    }
}
