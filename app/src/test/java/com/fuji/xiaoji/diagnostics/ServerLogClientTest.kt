package com.fuji.xiaoji.diagnostics

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ServerLogClientTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `检查发送 JSON 设备信息且仅在服务端明确要求时上传`() = runBlocking {
        MockWebServer().use { server ->
            val client = ServerLogClient(server.url("/").toString(), "device", "1.2.0")
            for (flag in listOf("0", "1")) {
                server.enqueue(MockResponse().setBody("""{"code":0,"data":{"upload":"$flag"}}"""))
                val before = System.currentTimeMillis()
                assertEquals(flag == "1", client.checkUpload())
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/app-api/app/checkUploadLog", request.path)
                assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
                val body = JSONObject(request.body.readUtf8())
                assertMetadata(body, before)
            }
        }
    }

    @Test fun `检查拒绝 HTTP 业务及异常响应且不立即重试`() = runBlocking {
        MockWebServer().use { server ->
            val client = ServerLogClient(server.url("/").toString(), "device", "1.2.0")
            for ((status, body) in listOf(503 to """{"code":0,"data":{"upload":"1"}}""",
                200 to """{"code":7,"data":{"upload":"1"}}""", 200 to "{}", 200 to "异常",
                200 to """{"code":0,"data":{"upload":"yes"}}""")) {
                server.enqueue(MockResponse().setResponseCode(status).setBody(body))
                assertIoFailure { client.checkUpload() }
            }
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun `上传使用 multipart 的 JSON data 与固定文件内容`() = runBlocking {
        MockWebServer().use { server ->
            val file = temporary.newFile("logs.zip").apply { writeText("文件快照") }
            server.enqueue(MockResponse().setBody("""{"code":0,"msg":"success","data":null}"""))
            val before = System.currentTimeMillis()
            ServerLogClient(server.url("/").toString(), "device", "1.2.0").upload(file)
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/app-api/app/uploadLog", request.path)
            assertTrue(request.getHeader("Content-Type")!!.startsWith("multipart/form-data; boundary="))
            val content = request.body.readUtf8()
            assertEquals(content.toByteArray().size.toLong(), request.getHeader("Content-Length")!!.toLong())
            assertTrue(content.contains("name=\"file\"; filename=\"logs.zip\""))
            assertTrue(content.contains("文件快照"))
            val data = content.substringAfter("name=\"data\"")
                .substringAfter("\r\n\r\n").substringBefore("\r\n--")
            assertMetadata(JSONObject(data), before)
            assertEquals("文件快照", file.readText())
        }
    }

    @Test fun `上传必须同时获得 HTTP 和业务成功`() = runBlocking {
        MockWebServer().use { server ->
            val client = ServerLogClient(server.url("/").toString(), "device", "1.2.0")
            val file = temporary.newFile("logs.zip").apply { writeText("日志") }
            for ((status, body) in listOf(500 to """{"code":0}""", 200 to """{"code":1}""",
                200 to "{}", 200 to "无效响应")) {
                server.enqueue(MockResponse().setResponseCode(status).setBody(body))
                assertIoFailure { client.upload(file) }
                assertTrue(file.exists())
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun `设备编号缺失时不请求服务器`() {
        assertThrows(IllegalArgumentException::class.java) { ServerLogClient("http://localhost", "", "1") }
    }

    @Test fun `请求登记前停止任务也不能发出迟到请求`() = runBlocking {
        MockWebServer().use { server ->
            val finished = CountDownLatch(1)
            lateinit var task: Job
            lateinit var http: OkHttpClient
            http = OkHttpClient.Builder().eventListener(object : EventListener() {
                override fun callStart(call: Call) {
                    // callStart 早于 Dispatcher 登记，此时 cancelAll 单独使用会漏掉此请求。
                    task.cancel()
                    http.dispatcher.cancelAll()
                }

                override fun callEnd(call: Call) { finished.countDown() }
                override fun callFailed(call: Call, ioe: IOException) { finished.countDown() }
            }).build()
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"upload":"0"}}"""))
            val client = ServerLogClient(server.url("/").toString(), "device", "1.2.0", http)
            task = launch(Dispatchers.IO, start = CoroutineStart.LAZY) { client.checkUpload() }
            task.start()
            task.join()
            assertTrue("应等待 HTTP 请求真正结束后再断言", finished.await(5, TimeUnit.SECONDS))
            assertEquals(0, server.requestCount)
        }
    }

    private fun assertMetadata(body: JSONObject, before: Long) {
        assertEquals(4, body.length())
        assertEquals("app", body.getString("type"))
        assertEquals("device", body.getString("equipCode"))
        assertEquals("1.2.0", body.getString("version"))
        assertTrue(body.getLong("timestamp") in before..System.currentTimeMillis())
    }

    private suspend fun assertIoFailure(action: suspend () -> Unit) {
        try {
            action()
            fail("应拒绝异常接口响应")
        } catch (_: IOException) { }
    }
}
