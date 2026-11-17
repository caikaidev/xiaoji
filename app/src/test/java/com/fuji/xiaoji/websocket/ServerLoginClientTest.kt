package com.fuji.xiaoji.websocket

import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ServerLoginClientTest {
    @Test fun `登录发送传入的账号密码并读取嵌套令牌`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"user":{"token":"abc"}}}"""))
            val before = System.currentTimeMillis()
            assertEquals("abc", ServerLoginClient(OkHttpClient()).login(
                server.url("/").toString(), "设备一",
                username = TEST_USERNAME, password = TEST_PASSWORD,
            ))
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/app-api/app/login", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertEquals(TEST_USERNAME, body.getString("username"))
            assertEquals(TEST_PASSWORD, body.getString("password"))
            assertEquals("设备一", body.getString("equipCode"))
            assertTrue(body.getLong("timestamp") in before..System.currentTimeMillis())
        }
    }

    @Test(timeout = 10_000) fun `切换服务地址和账号后不复用旧配置`() {
        MockWebServer().use { first ->
            MockWebServer().use { second ->
                val client = ServerLoginClient(OkHttpClient())
                val passwords = listOf("first-test-password", " p@ss+&=?\"中文 ")
                val targets = listOf(first to "/gateway/", second to "/tenant/")
                targets.forEachIndexed { index, (server, prefix) ->
                    val username = "configured-user-$index"
                    val token = "token-$index"
                    server.enqueue(MockResponse().setBody(
                        JSONObject().put("code", 0).put("data",
                            JSONObject().put("user", JSONObject().put("token", token))).toString(),
                    ))
                    assertEquals(token, client.login(
                        server.url(prefix).toString(), "device",
                        username = username, password = passwords[index],
                    ))
                    val request = server.takeRequest()
                    assertEquals(prefix + "app-api/app/login", request.path)
                    val body = JSONObject(request.body.readUtf8())
                    assertEquals(username, body.getString("username"))
                    // 密码中的首尾空格、引号、符号和中文必须原样传递。
                    assertEquals(passwords[index], body.getString("password"))
                    assertEquals("device", body.getString("equipCode"))
                }
                assertEquals(1, first.requestCount)
                assertEquals(1, second.requestCount)
            }
        }
    }

    @Test fun `业务失败或空令牌不得建立连接`() {
        MockWebServer().use { server ->
            for (body in listOf("""{"code":1}""", """{"code":0,"data":{"user":{"token":""}}}""")) {
                server.enqueue(MockResponse().setBody(body))
                assertThrows(IllegalStateException::class.java) {
                    ServerLoginClient(OkHttpClient()).login(
                        server.url("/").toString(), "device",
                        username = TEST_USERNAME, password = TEST_PASSWORD,
                    )
                }
            }
            server.enqueue(MockResponse().setResponseCode(401))
            assertThrows(IllegalStateException::class.java) {
                ServerLoginClient(OkHttpClient()).login(
                    server.url("/").toString(), "device",
                    username = TEST_USERNAME, password = TEST_PASSWORD,
                )
            }
        }
    }

    @Test fun `穿透服务不可用时保留状态码且不泄露响应`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404).setBody("私密响应内容"))
            val error = assertThrows(LoginHttpException::class.java) {
                ServerLoginClient(OkHttpClient()).login(
                    server.url("/").toString(), "device",
                    username = TEST_USERNAME, password = TEST_PASSWORD,
                )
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

    @Test fun `安全 WS 保留协议端口路径和非鉴权参数`() {
        val url = ServerLoginClient.authenticatedUrl(
            "wss://server.example.com:9443/prefix/app-api/app/ws?token=old&equipCode=old&keep=1",
            "new+&=?", "设备二",
        )
        assertTrue(url.startsWith("wss://server.example.com:9443/"))
        val parsed = url.replaceFirst("wss://", "https://").toHttpUrl()
        assertEquals("server.example.com", parsed.host)
        assertEquals(9443, parsed.port)
        assertEquals("/prefix/app-api/app/ws", parsed.encodedPath)
        assertEquals("1", parsed.queryParameter("keep"))
        assertEquals(listOf("new+&=?"), parsed.queryParameterValues("token"))
        assertEquals(listOf("设备二"), parsed.queryParameterValues("equipCode"))
    }

    companion object {
        // 只使用测试凭据，避免测试继续依赖生产代码中的旧默认账号。
        private const val TEST_USERNAME = "fixture-user"
        private const val TEST_PASSWORD = "fixture-password"
    }
}
