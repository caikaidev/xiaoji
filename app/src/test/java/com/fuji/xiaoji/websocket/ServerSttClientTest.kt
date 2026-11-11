package com.fuji.xiaoji.websocket

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ServerSttClientTest {
    @Test fun `识别文本通过 HTTP 上报 app 类型及同一设备编号`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"data":null}"""))
            ServerSttClient().submit(server.url("/").toString(), "device", "0.0.1", "打开右面的监控")
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/app-api/app/stt", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertEquals("app", body.getString("type"))
            assertEquals("device", body.getString("equipCode"))
            assertEquals("打开右面的监控", body.getString("content"))
            assertEquals("0.0.1", body.getString("version"))
            assertTrue(body.getLong("timestamp") > 0)
        }
    }

    @Test fun `测试结果同时保留 HTTP 和业务失败信息`() {
        MockWebServer().use { server ->
            for ((http, body, expectedCode) in listOf(
                Triple(200, "{\"code\":1}", 1), Triple(503, "服务不可用", null), Triple(200, "无效响应", null)
            )) {
                server.enqueue(MockResponse().setResponseCode(http).setBody(body))
                val result = ServerSttClient().test(server.url("/").toString(), "device", "0.0.1", "测试")
                assertFalse(result.successful)
                assertEquals(http, result.httpCode)
                assertEquals(expectedCode, result.businessCode)
                assertTrue(result.elapsedMillis >= 0)
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun `HTTP 成功但业务失败仍报错且不自动重发`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":1}"""))
            assertThrows(IllegalStateException::class.java) {
                ServerSttClient().submit(server.url("/").toString(), "device", "0.0.1", "测试")
            }
            assertEquals(1, server.requestCount)
        }
    }
}
