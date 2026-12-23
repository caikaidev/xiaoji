package com.fuji.xiaoji.websocket

import com.fuji.xiaoji.BuildConfig
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ServerDeviceTokenClientTest {
    @Test fun `新安装和旧默认配置按版本选择连接地址并保留自定义地址`() {
        val driver = BuildConfig.FLAVOR == "driver"
        val expected = if (driver) BuildConfig.DRIVER_WS_URL else BuildConfig.WS_URL
        if (BuildConfig.PRODUCTION && driver) assertEquals("ws://116.148.230.176:9000/gateway/app-api/app/phone", expected)
        assertEquals(expected, resolveSocketUrl(null))
        assertEquals(expected, resolveSocketUrl(BuildConfig.WS_URL))
        val custom = "wss://example.org/testing?channel=1"
        assertEquals(custom, resolveSocketUrl(custom))
    }

    @Test fun `握手使用对应版本的地址和设备参数`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"user":{"token":"tok"}}}"""))
            val endpoint = resolveSocketUrl(null)
            if (endpoint.isBlank()) return@use
            val url = ServerDeviceTokenClient(OkHttpClient()).fetchWebSocketUrl(
                endpoint, server.url("/").toString(), "device", "1.0",
            )
            assertEquals(endpoint.substringBefore("?"), url.substringBefore("?"))
            val parsed = url.replaceFirst("ws", "http").toHttpUrl()
            assertEquals("device", parsed.queryParameter("equipCode"))
            assertEquals("tok", parsed.queryParameter("token"))
            assertNull(parsed.queryParameter("client_type"))
            val requestBody = JSONObject(server.takeRequest().body.readUtf8())
            if (BuildConfig.FLAVOR == "driver") assertEquals("phone", requestBody.getString("client_type"))
            else assertFalse(requestBody.has("client_type"))
        }
    }

    @Test fun `请求字段与路径正确且动态透传新增字段`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"msg":"success","data":{"user":{"name":"device","carPlate":"浙BZH008","token":"a+&=?#","extra":123,"enabled":true,"empty":"","absent":null}}}"""))
            val before = System.currentTimeMillis()
            val parameters = ServerDeviceTokenClient(OkHttpClient(), clientType = "")
                .fetch(server.url("/").toString(), "device", "1.2.3")
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/app-api/app/token", request.path)
            assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
            val body = JSONObject(request.body.readUtf8())
            assertEquals(setOf("type", "equipCode", "timestamp", "version"), body.keys().asSequence().toSet())
            assertEquals("app", body.getString("type"))
            assertEquals("device", body.getString("equipCode"))
            assertEquals("1.2.3", body.getString("version"))
            assertTrue(body.getLong("timestamp") in before..System.currentTimeMillis())
            assertEquals("123", parameters["extra"])
            assertEquals("true", parameters["enabled"])
            assertEquals("", parameters["empty"])
            assertFalse(parameters.containsKey("absent"))
            val url = ServerDeviceTokenClient.appendToUrl("https://example.com/page", parameters).toHttpUrl()
            assertEquals("浙BZH008", url.queryParameter("carPlate"))
            assertEquals("a+&=?#", url.queryParameter("token"))
            assertEquals("device", url.queryParameter("name"))
        }
    }

    @Test fun `保留已有参数和片段并替换全部同名旧值`() {
        val result = ServerDeviceTokenClient.appendToUrl(
            "https://example.com/page?source=ws&token=old&token=older&next=a%26b#/route?tab=1",
            mapOf("token" to "a+&=?#", "carPlate" to "浙BZH008", "empty" to ""),
        ).toHttpUrl()
        assertEquals("ws", result.queryParameter("source"))
        assertEquals("a&b", result.queryParameter("next"))
        assertEquals(listOf("a+&=?#"), result.queryParameterValues("token"))
        assertEquals("浙BZH008", result.queryParameter("carPlate"))
        assertEquals("", result.queryParameter("empty"))
        assertEquals("/route?tab=1", result.fragment)
    }

    @Test fun `配置首页只带当前 token 和发送给接口的设备编号`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"user":{"token":"a+&=?#","equipCode":"other","name":"driver"}}}"""))
            val url = ServerDeviceTokenClient(OkHttpClient(), clientType = "phone").fetchHomeUrl(
                "http://192.0.2.1:8080/home?source=app&token=old&token=older&equipCode=old#/home",
                server.url("/").toString(), "设备+1", "1.2.3",
            ).toHttpUrl()
            val request = server.takeRequest()
            assertEquals("/app-api/app/token", request.path)
            assertEquals("设备+1", JSONObject(request.body.readUtf8()).getString("equipCode"))
            assertEquals(8080, url.port)
            assertEquals(setOf("source", "token", "equipCode", "client_type"), url.queryParameterNames)
            assertEquals("phone", url.queryParameter("client_type"))
            assertEquals("app", url.queryParameter("source"))
            assertEquals(listOf("a+&=?#"), url.queryParameterValues("token"))
            assertEquals(listOf("设备+1"), url.queryParameterValues("equipCode"))
            assertEquals("/home", url.fragment)
        }
    }

    @Test fun `使用设备令牌完成 WebSocket 握手`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(
                """{"code":0,"data":{"user":{"token":"a+&=?#","name":"driver","equipCode":"other"}}}""",
            ))
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
            val client = OkHttpClient()
            val wsUrl = server.url("/app-api/app/ws?source=app&token=old&token=older&equipCode=old")
                .toString().replaceFirst("http://", "ws://")
            val url = ServerDeviceTokenClient(client, clientType = "").fetchWebSocketUrl(
                wsUrl, server.url("/gateway/").toString(), "设备+1", "1.2.3",
            )
            assertTrue(url.startsWith("ws://"))
            val opened = CountDownLatch(1)
            val socket = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                    opened.countDown()
                }
            })
            try {
                assertTrue("WebSocket 握手超时", opened.await(5, TimeUnit.SECONDS))
                val tokenRequest = server.takeRequest()
                assertEquals("POST", tokenRequest.method)
                assertEquals("/gateway/app-api/app/token", tokenRequest.path)
                val body = JSONObject(tokenRequest.body.readUtf8())
                assertEquals(setOf("type", "equipCode", "timestamp", "version"), body.keys().asSequence().toSet())
                assertEquals("设备+1", body.getString("equipCode"))
                val handshake = server.takeRequest()
                assertEquals("GET", handshake.method)
                assertEquals("websocket", handshake.getHeader("Upgrade"))
                val requestUrl = handshake.requestUrl!!
                assertEquals("/app-api/app/ws", requestUrl.encodedPath)
                assertEquals(setOf("source", "token", "equipCode"), requestUrl.queryParameterNames)
                assertEquals("app", requestUrl.queryParameter("source"))
                assertEquals(listOf("a+&=?#"), requestUrl.queryParameterValues("token"))
                assertEquals(listOf("设备+1"), requestUrl.queryParameterValues("equipCode"))
            } finally {
                socket.cancel()
            }
        }
    }

    @Test fun `WSS 保留协议端口路径和其他参数`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"user":{"token":"new-token"}}}"""))
            val url = ServerDeviceTokenClient(OkHttpClient()).fetchWebSocketUrl(
                "wss://server.example.com:9443/prefix/app-api/app/ws?keep=1",
                server.url("/").toString(), "device", "1.2.3",
            )
            assertTrue(url.startsWith("wss://"))
            val parsed = url.replaceFirst("wss://", "https://").toHttpUrl()
            assertEquals("server.example.com", parsed.host)
            assertEquals(9443, parsed.port)
            assertEquals("/prefix/app-api/app/ws", parsed.encodedPath)
            assertEquals("1", parsed.queryParameter("keep"))
            assertEquals("new-token", parsed.queryParameter("token"))
        }
    }

    @Test fun `令牌响应缺少有效 token 时拒绝首页加载和 WS 握手`() {
        MockWebServer().use { server ->
            val client = ServerDeviceTokenClient(OkHttpClient())
            for (user in listOf("{}", """{"token":" "}""", """{"token":null}""")) {
                val response = """{"code":0,"data":{"user":$user}}"""
                server.enqueue(MockResponse().setBody(response))
                assertThrows(IllegalStateException::class.java) {
                    client.fetchHomeUrl("http://192.0.2.1/home", server.url("/").toString(), "device", "1.2.3")
                }
                server.enqueue(MockResponse().setBody(response))
                assertThrows(IllegalStateException::class.java) {
                    client.fetchWebSocketUrl("ws://192.0.2.1/app-api/app/ws", server.url("/").toString(), "device", "1.2.3")
                }
            }
        }
    }

    @Test fun `空字段表不改URL且复合值保留JSON文本`() {
        val url = "https://example.com/page?#/route"
        assertEquals(url, ServerDeviceTokenClient.appendToUrl(url, emptyMap()))
        val values = ServerDeviceTokenClient.parse("""{"code":0,"data":{"user":{"profile":{"id":1},"roles":["driver"]}}}""")
        assertEquals(1, JSONObject(values.getValue("profile")).getInt("id"))
        assertEquals("""["driver"]""", values["roles"])
    }

    @Test fun `业务失败和结构异常不得当成功缓存`() {
        for (body in listOf(
            """{"code":1,"data":{"user":{"token":"secret"}}}""",
            """{"data":{"user":{}}}""",
            """{"code":0,"data":{}}""",
            """{"code":0,"data":{"user":null}}""",
        )) {
            assertThrows(IllegalStateException::class.java) { ServerDeviceTokenClient.parse(body) }
        }
    }

    @Test fun `HTTP失败不泄露响应正文`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500).setBody("secret-token"))
            val error = assertThrows(DeviceTokenHttpException::class.java) {
                ServerDeviceTokenClient(OkHttpClient(), clientType = "").fetch(server.url("/").toString(), "device", "1")
            }
            assertEquals(500, error.statusCode)
            assertFalse(error.message.orEmpty().contains("secret-token"))
        }
    }

    @Test fun `指定 client_type 时在 token 请求体中携带`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"user":{"token":"driver-token"}}}"""))
            val parameters = ServerDeviceTokenClient(OkHttpClient(), clientType = "phone")
                .fetch(server.url("/").toString(), "driver-uuid", "0.1.8")
            val body = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals(setOf("type", "equipCode", "timestamp", "version", "client_type"), body.keys().asSequence().toSet())
            assertEquals("phone", body.getString("client_type"))
            assertEquals("driver-token", parameters["token"])
        }
    }
}
