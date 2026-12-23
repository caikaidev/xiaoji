package com.fuji.xiaoji.update

import com.fuji.foundation.update.UpdateDecider
import com.fuji.foundation.update.UpdateResult
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ServerVersionClientTest {
    private val data = """{"versionCode":5,"versionName":"1.2.3","content":"修复#优化","minSupport":3,"url":"https://example.com/app.apk","deviceList":["设备一","TEST-*"]}"""

    @Test fun `以 app 类型和当前版本提交 JSON 并解析升级策略`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"msg":"success","data":$data}"""))
            val before = System.currentTimeMillis()
            val info = ServerVersionClient(clientType = "").check(server.url("/app-api/app/version").toString(), "设备一", "1.0", 2)!!
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/app-api/app/version", request.path)
            assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
            val body = JSONObject(request.body.readUtf8())
            assertEquals(5, body.length())
            assertEquals("app", body.getString("type"))
            assertEquals("设备一", body.getString("equipCode"))
            assertEquals("1.0", body.getString("version"))
            assertEquals(2L, body.getLong("versionCode"))
            assertTrue(body.getLong("timestamp") in before..System.currentTimeMillis())
            assertEquals(5L, info.versionCode)
            assertEquals("1.2.3", info.versionName)
            assertEquals("修复\n优化", info.displayContent)
            assertTrue((UpdateDecider.decide(info, 2, "设备一") as UpdateResult.UpdateAvailable).force)
            assertTrue(UpdateDecider.decide(info, 2, "其他设备") is UpdateResult.NoUpdate)
        }
    }

    @Test fun `兼容接口示例中被拆分的白名单数组字符串`() {
        MockWebServer().use { server ->
            val payload = JSONObject(data).put("deviceList", org.json.JSONArray(listOf("[\"012345678041\"", "\"012345678047\"]")))
            server.enqueue(MockResponse().setBody("""{"code":0,"data":$payload}"""))
            val info = ServerVersionClient().check(server.url("/").toString(), "012345678041", "1.0", 1)!!
            assertEquals(listOf("012345678041", "012345678047"), info.deviceList)
            assertTrue(UpdateDecider.decide(info, 1, "012345678041") is UpdateResult.UpdateAvailable)
            assertTrue(UpdateDecider.decide(info, 1, "其他设备") is UpdateResult.NoUpdate)
        }
    }

    @Test fun `空 data 表示暂无升级`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"data":null}"""))
            assertNull(ServerVersionClient().check(server.url("/").toString(), "设备", "1.0", 1))
        }
    }

    @Test fun `拒绝 HTTP 业务失败及无效信封和白名单`() {
        MockWebServer().use { server ->
            val responses = listOf(
                503 to """{"code":0,"data":$data}""",
                200 to """{"code":1,"msg":"失败","data":$data}""",
                200 to """{"data":$data}""",
                200 to "不是 JSON",
                200 to """{"code":0,"data":"错误"}""",
                200 to """{"code":0,"data":{"deviceList":"错误"}}""",
                200 to """{"code":0,"data":{"deviceList":[null]}}""",
            )
            for ((status, body) in responses) {
                server.enqueue(MockResponse().setResponseCode(status).setBody(body))
                assertThrows(IOException::class.java) {
                    ServerVersionClient(clientType = "").check(server.url("/").toString(), "设备", "1.0", 1)
                }
            }
        }
    }

    @Test fun `指定 client_type 时在版本检查请求体中携带`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"code":0,"data":null}"""))
            assertNull(ServerVersionClient(clientType = "phone").check(server.url("/app-api/app/version").toString(), "driver-uuid", "0.1.8", 18))
            val body = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals(6, body.length())
            assertEquals("phone", body.getString("client_type"))
            assertEquals("driver-uuid", body.getString("equipCode"))
        }
    }
}
