package com.fuji.xiaoji.websocket

import com.fuji.foundation.websocket.OkHttpWebSocketTransport
import com.fuji.foundation.websocket.WebSocketConfig
import com.fuji.foundation.websocket.WebSocketManager
import com.fuji.foundation.websocket.WebSocketStatus
import com.fuji.xiaoji.assistant.Command
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class VoiceServerIntegrationTest {
    @Test fun voiceRequestRecoversFromLongBackoffAndIsDeliveredOnce() = runBlocking {
        MockWebServer().use { server ->
            // 模拟服务暂不可用，先把真实连接管理器推进到 60 秒退避。
            repeat(6) { server.enqueue(MockResponse().setResponseCode(503)) }
            val delivered = AtomicInteger()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    delivered.incrementAndGet()
                    val request = JSONObject(text)
                    webSocket.send(JSONObject().put("version", 1).put("type", "voice.response")
                        .put("requestId", request.getString("requestId"))
                        .put("result", JSONObject().put("action", "reply").put("say", "连接已恢复")).toString())
                }
            }))
            server.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val manager = WebSocketManager(OkHttpWebSocketTransport(), scope,
                { System.nanoTime() / 1_000_000 }, jitter = { it })
            try {
                manager.networkChanged("test")
                manager.start(WebSocketConfig(server.url("/voice").toString().replace("http:", "ws:"), true, true))
                repeat(6) { index ->
                    withTimeout(5_000) {
                        manager.state.first { it.status == WebSocketStatus.RETRY_WAIT && it.retryAttempt == index + 1 }
                    }
                    if (index < 5) manager.ensureConnected()
                }
                assertEquals(60_000L, manager.state.value.retryDelayMillis)
                val client = VoiceServerClient(manager.state, manager.messages, MutableStateFlow(0L),
                    { text, id -> manager.send(text, id) }, ensureConnected = manager::ensureConnected)
                // 不等后台的 60 秒退避，客户端恢复连接后只投递本轮一次。
                val reply = withTimeout(5_000) { client.request("你好小集", 0) }
                assertEquals(Command.Reply("连接已恢复"), (reply.decision as VoiceServerProtocol.Decision.Builtin).command)
                assertTrue(client.isCurrent(reply))
                assertEquals(1, delivered.get())
                assertEquals(7, server.requestCount)
            } finally { manager.stop(); scope.cancel() }
        }
    }

    @Test fun realServerRoundTripThroughConnectionManager() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val request = JSONObject(text)
                    webSocket.send(JSONObject().put("version", 1).put("type", "voice.response")
                        .put("requestId", request.getString("requestId"))
                        .put("result", JSONObject().put("action", "reply")
                            .put("say", "已收到：" + request.getJSONObject("payload").getString("text"))).toString())
                }
            }))
            server.start()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val manager = WebSocketManager(OkHttpWebSocketTransport(), scope, { System.nanoTime() / 1_000_000 })
            try {
                manager.networkChanged("test")
                manager.start(WebSocketConfig(server.url("/voice").toString().replace("http:", "ws:"), true, true))
                val client = VoiceServerClient(manager.state, manager.messages, MutableStateFlow(0L),
                    { text, id -> manager.send(text, id) })
                val reply = client.request("你好小集", 0)
                assertEquals(Command.Reply("已收到：你好小集"), (reply.decision as VoiceServerProtocol.Decision.Builtin).command)
                assertTrue(client.isCurrent(reply))
            } finally { manager.stop(); scope.cancel() }
        }
    }
}
