package com.fuji.xiaoji.websocket

import com.fuji.foundation.websocket.OkHttpWebSocketTransport
import com.fuji.foundation.websocket.WebSocketConfig
import com.fuji.foundation.websocket.WebSocketManager
import com.fuji.xiaoji.assistant.Command
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceServerIntegrationTest {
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
