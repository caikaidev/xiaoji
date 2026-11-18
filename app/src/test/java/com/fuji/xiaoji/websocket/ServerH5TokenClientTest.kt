package com.fuji.xiaoji.websocket

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ServerH5TokenClientTest {
    @Test fun `请求字段与路径正确且动态透传新增字段`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"msg":"success","data":{"user":{"name":"device","carPlate":"浙BZH008","token":"a+&=?#","extra":123,"enabled":true,"empty":"","absent":null}}}"""))
            val before = System.currentTimeMillis()
            val parameters = ServerH5TokenClient(OkHttpClient())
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
            val url = ServerH5TokenClient.appendToUrl("https://example.com/page", parameters).toHttpUrl()
            assertEquals("浙BZH008", url.queryParameter("carPlate"))
            assertEquals("a+&=?#", url.queryParameter("token"))
            assertEquals("device", url.queryParameter("name"))
        }
    }

    @Test fun `保留已有参数和片段并替换全部同名旧值`() {
        val result = ServerH5TokenClient.appendToUrl(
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
            val url = ServerH5TokenClient(OkHttpClient()).fetchHomeUrl(
                "http://192.0.2.1:8080/home?source=app&token=old&token=older&equipCode=old#/home",
                server.url("/").toString(), "设备+1", "1.2.3",
            ).toHttpUrl()
            val request = server.takeRequest()
            assertEquals("/app-api/app/token", request.path)
            assertEquals("设备+1", JSONObject(request.body.readUtf8()).getString("equipCode"))
            assertEquals(8080, url.port)
            assertEquals(setOf("source", "token", "equipCode"), url.queryParameterNames)
            assertEquals("app", url.queryParameter("source"))
            assertEquals(listOf("a+&=?#"), url.queryParameterValues("token"))
            assertEquals(listOf("设备+1"), url.queryParameterValues("equipCode"))
            assertEquals("/home", url.fragment)
        }
    }

    @Test fun `首页登录响应缺少有效 token 时失败`() {
        MockWebServer().use { server ->
            val client = ServerH5TokenClient(OkHttpClient())
            for (user in listOf("{}", """{"token":" "}""", """{"token":null}""")) {
                server.enqueue(MockResponse().setBody("""{"code":0,"data":{"user":$user}}"""))
                assertThrows(IllegalStateException::class.java) {
                    client.fetchHomeUrl("http://192.0.2.1/home", server.url("/").toString(), "device", "1.2.3")
                }
            }
        }
    }

    @Test fun `空字段表不改URL且复合值保留JSON文本`() {
        val url = "https://example.com/page?#/route"
        assertEquals(url, ServerH5TokenClient.appendToUrl(url, emptyMap()))
        val values = ServerH5TokenClient.parse("""{"code":0,"data":{"user":{"profile":{"id":1},"roles":["driver"]}}}""")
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
            assertThrows(IllegalStateException::class.java) { ServerH5TokenClient.parse(body) }
        }
    }

    @Test fun `HTTP失败不泄露响应正文`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500).setBody("secret-token"))
            val error = assertThrows(IllegalStateException::class.java) {
                ServerH5TokenClient(OkHttpClient()).fetch(server.url("/").toString(), "device", "1")
            }
            assertFalse(error.message.orEmpty().contains("secret-token"))
        }
    }
}
