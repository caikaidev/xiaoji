package com.fuji.xiaoji.location

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ServerBdsClientTest {
    private val sample = PendingLocation(7, 1_792_800_000_123, 29.1234567, 121.1234567, 10f)

    @Test fun `定位以 app 类型上传并保留采集时间及转换坐标速度`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"data":null}"""))
            assertTrue(ServerBdsClient().submit(server.url("/").toString(), "device", "1.2.1", sample))
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/app-api/app/bds", request.path)
            assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
            val body = JSONObject(request.body.readUtf8())
            assertEquals(7, body.length())
            assertEquals("app", body.getString("type"))
            assertEquals("device", body.getString("equipCode"))
            assertEquals("1.2.1", body.getString("version"))
            assertEquals(sample.capturedAtMillis, body.getLong("timestamp"))
            assertEquals(121.123457, body.getDouble("lngWgs"), 0.00000001)
            assertEquals(29.123457, body.getDouble("latWgs"), 0.00000001)
            assertEquals(36, body.getInt("speed"))
        }
    }

    @Test fun `缺少速度时上报零`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0}"""))
            assertTrue(ServerBdsClient().submit(server.url("/").toString(), "device", "1", sample.copy(speedMps = null)))
            assertEquals(0, JSONObject(server.takeRequest().body.readUtf8()).getInt("speed"))
        }
    }

    @Test fun `HTTP 或业务失败及无效响应都不能确认上传成功`() {
        MockWebServer().use { server ->
            for ((status, body) in listOf(503 to """{"code":0}""", 200 to """{"code":1}""",
                200 to "无效响应", 200 to "{}")) {
                server.enqueue(MockResponse().setResponseCode(status).setBody(body))
                assertFalse(ServerBdsClient().submit(server.url("/").toString(), "device", "1", sample))
            }
            assertEquals(4, server.requestCount)
        }
    }
}
