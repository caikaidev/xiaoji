package com.fuji.xiaoji.websocket

import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ServerLoginClientTest {
    @Test fun `登录发送约定字段并读取嵌套令牌`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"user":{"token":"abc"}}}"""))
            val before = System.currentTimeMillis()
            assertEquals("abc", ServerLoginClient(OkHttpClient()).login(server.url("/").toString(), "设备一"))
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/app-api/app/login", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertEquals("bjh", body.getString("username"))
            assertEquals("123456", body.getString("password"))
            assertEquals("设备一", body.getString("equipCode"))
            assertTrue(body.getLong("timestamp") in before..System.currentTimeMillis())
        }
    }

    @Test fun `业务失败或空令牌不得建立连接`() {
        MockWebServer().use { server ->
            for (body in listOf("""{"code":1}""", """{"code":0,"data":{"user":{"token":""}}}""")) {
                server.enqueue(MockResponse().setBody(body))
                assertThrows(IllegalStateException::class.java) {
                    ServerLoginClient(OkHttpClient()).login(server.url("/").toString(), "device")
                }
            }
            server.enqueue(MockResponse().setResponseCode(401))
            assertThrows(IllegalStateException::class.java) {
                ServerLoginClient(OkHttpClient()).login(server.url("/").toString(), "device")
            }
        }
    }

    @Test fun `穿透服务不可用时保留状态码且不泄露响应`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404).setBody("私密响应内容"))
            val error = assertThrows(LoginHttpException::class.java) {
                ServerLoginClient(OkHttpClient()).login(server.url("/").toString(), "device")
            }
            assertEquals(404, error.statusCode)
            assertFalse(error.message.orEmpty().contains("私密响应内容"))
        }
    }

    @Test fun `鉴权查询参数编码且替换旧值`() {
        val url = ServerLoginClient.authenticatedUrl("ws://120.26.47.4:9611/app-api/app/ws?token=old&equipCode=old", "a+&=?", "设备一")
        assertTrue(url.startsWith("ws://120.26.47.4:9611/app-api/app/ws?"))
        val parsed = url.replaceFirst("ws://", "http://").toHttpUrl()
        assertEquals(listOf("a+&=?"), parsed.queryParameterValues("token"))
        assertEquals(listOf("设备一"), parsed.queryParameterValues("equipCode"))
    }
}
