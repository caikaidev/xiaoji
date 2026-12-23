package com.fuji.xiaoji.websocket

import com.fuji.xiaoji.BuildConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BusinessHeartbeatTest {
    @Test fun `连接后立即发业务心跳每三十秒一次取消后停止`() = runTest {
        val sent = mutableListOf<String>()
        val job = launch { BusinessHeartbeat("device", "1.2", { 123L }).run { sent += it; true } }
        runCurrent()
        assertEquals(1, sent.size)
        val data = JSONObject(sent.single()).getJSONObject("data")
        assertEquals("keep_alived", data.getString("cmdType"))
        assertEquals("device", data.getString("equipCode"))
        assertEquals("1.2", data.getString("version"))
        advanceTimeBy(30_000); runCurrent()
        assertEquals(2, sent.size)
        for (packet in sent) {
            val payload = JSONObject(packet).getJSONObject("data")
            assertEquals("app", payload.getString("type"))
            if (BuildConfig.FLAVOR == "driver") {
                assertEquals("phone", payload.getString("client_type"))
            } else {
                assertFalse(payload.has("client_type"))
            }
        }
        job.cancelAndJoin()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(2, sent.size)
    }
    @Test fun `发送失败停止本连接心跳`() = runTest {
        var count = 0
        BusinessHeartbeat("d", "1", { 1L }).run { count++; false }
        assertEquals(1, count)
    }
}
