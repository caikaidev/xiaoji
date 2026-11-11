package com.fuji.xiaoji.websocket

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineStart
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WsCommandTestClientTest {
    @Test fun `测试入口按选择发送 app 或 h5 明文且不携带关联扩展`() = runBlocking {
        MockWebServer().use { server ->
            for (type in listOf("app", "h5")) {
                server.enqueue(MockResponse().setBody("""{"code":0}"""))
                val result = ServerSttClient().testCancellable(server.url("/").toString(), "device", "1.2.3", "打开右面的监控", type)
                assertTrue(result.successful)
                val request = server.takeRequest()
                assertEquals("/app-api/app/stt", request.path)
                assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
                val body = JSONObject(request.body.readUtf8())
                assertEquals(type, body.getString("type"))
                assertEquals("device", body.getString("equipCode"))
                assertEquals("1.2.3", body.getString("version"))
                assertEquals("打开右面的监控", body.getString("content"))
                assertTrue(body.getLong("timestamp") > 0)
                assertFalse(body.has("requestId"))
            }
        }
    }
    @Test fun `业务拒绝不能显示下发成功`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":1}"""))
            assertFalse(ServerSttClient().testCancellable(server.url("/").toString(), "d", "1", "测试", "app").successful)
            assertEquals(1, server.requestCount)
        }
    }
    @Test fun `页面销毁取消进行中请求且不重发`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                ServerSttClient().testCancellable(server.url("/").toString(), "d", "1", "测试", "app")
            }
            assertNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            assertEquals(1, server.requestCount)
        }
    }
    @Test fun `非法类型和空文本在联网前拒绝`() {
        MockWebServer().use { server ->
            for ((type, text) in listOf("unknown" to "测试", "app" to " ")) {
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { ServerSttClient().testCancellable(server.url("/").toString(), "d", "1", text, type) }
                }
            }
            assertEquals(0, server.requestCount)
        }
    }
}
