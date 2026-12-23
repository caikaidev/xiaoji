package com.fuji.xiaoji.websocket

import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.camera.VehiclePlateState
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VehiclePlateBindingTest {
    @Test fun `仅车机取到有效令牌后触发绑定`() {
        MockWebServer().use { server ->
            val base = server.url("/gateway").toString()
            val calls = mutableListOf<List<String>>()
            val client = ServerDeviceTokenClient(onToken = { url, device ->
                calls.add(listOf(url, device))
            })
            for (value in listOf("", "  ", "test-token")) {
                server.enqueue(MockResponse().setBody("""{"code":0,"data":{"user":{"token":"$value"}}}"""))
                client.fetch(base, "device", "1")
            }
            if (BuildConfig.FLAVOR == "xiaoji") {
                assertEquals(listOf(listOf(base, "device")), calls)
            } else {
                assertTrue(calls.isEmpty())
            }
        }
    }

    @Test fun `历史结果和空白车牌不得参与绑定`() {
        val current = VehiclePlateState(lastPlate = "沪A12345", fresh = true)
        assertEquals("沪A12345", current.bindingPlate())
        assertNull(current.failure("查询失败").bindingPlate())
        assertNull(current.querying().bindingPlate())
        assertNull(current.copy(lastPlate = "  ").bindingPlate())
    }

    @Test fun `上报车牌且无车牌时保留显式空值`() {
        MockWebServer().use { server ->
            val base = server.url("/gateway/").toString()
            for (plate in listOf("082+浙B0F536", "沪A12345", null)) {
                server.enqueue(MockResponse().setBody("""{"code":0,"data":null}"""))
                assertTrue(VehiclePlateBinding.submit(base, "device", plate))
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/gateway/app-api/app/device-bind/bind-by-plate", request.path)
                val body = JSONObject(request.body.readUtf8())
                assertEquals("device", body.getString("equipCode"))
                assertEquals(setOf("equipCode", "carPlate"), body.keys().asSequence().toSet())
                if (plate == null) assertTrue(body.isNull("carPlate"))
                else assertEquals(plate, body.getString("carPlate"))
            }
        }
    }
}
