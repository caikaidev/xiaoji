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
    fun `来电上报发送设备号与号码并解析开启接听和播报字段`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody(
                    """{"code":0,"msg":"success","data":{"enableAnswer":true,"listen":true,"content":"调度员来电，是否接听？"}}""",
                ),
            )
            val before = System.currentTimeMillis()
            val decision = ServerIncomingCallClient(OkHttpClient(), clientType = "phone").reportCancellable(
                baseUrl = server.url("/gateway/").toString(),
                equipCode = "driver-uuid-1",
                version = "0.1.8",
                phone = "13800138000",
                callerName = "张调度",
            )
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/gateway/app-api/app/incomingCall", request.path)
            assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
            val body = JSONObject(request.body.readUtf8())
            assertEquals("app", body.getString("type"))
            assertEquals("driver-uuid-1", body.getString("equipCode"))
            assertEquals("0.1.8", body.getString("version"))
            assertEquals("phone", body.getString("client_type"))
            assertEquals("13800138000", body.getString("phone"))
            assertEquals("张调度", body.getString("callerName"))
            assertTrue(body.getLong("timestamp") in before..System.currentTimeMillis())

            assertTrue(decision.enableAnswer)
            assertTrue(decision.listen)
            assertEquals("调度员来电，是否接听？", decision.announcement)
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
        assertTrue(listenOnly.enableAnswer)
        assertTrue(listenOnly.listen)
    }

    @Test
    fun `无号码和无 clientType 时省略可选字段`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"enableAnswer":false}}"""))
            val decision = ServerIncomingCallClient(OkHttpClient(), clientType = "").report(
                baseUrl = server.url("/").toString(),
                equipCode = "device-1",
                version = "1.0.0",
                phone = null,
                callerName = null,
            )
            assertFalse(decision.enableAnswer)
            val body = JSONObject(server.takeRequest().body.readUtf8())
            assertFalse(body.has("client_type"))
            assertFalse(body.has("phone"))
            assertFalse(body.has("callerName"))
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
                    ServerIncomingCallClient(OkHttpClient(), clientType = "phone")
                        .report(server.url("/").toString(), "device-1", "1.0", "13800138000")
                }
            }
        }
    }
}
