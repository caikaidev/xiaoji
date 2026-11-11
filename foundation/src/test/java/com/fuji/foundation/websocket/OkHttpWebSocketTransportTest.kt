package com.fuji.foundation.websocket

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class OkHttpWebSocketTransportTest {
    private class Events : WebSocketTransport.Listener {
        val events = LinkedBlockingQueue<String>()
        override fun onOpen() { events.offer("open") }
        override fun onText(text: String) { events.offer(text) }
        override fun onUnsupportedMessage() { events.offer("binary") }
        override fun onClosed(code: Int) { events.offer("close:$code") }
        override fun onFailure(problem: WebSocketProblem, httpCode: Int?, retryable: Boolean) {
            events.offer("$problem:$httpCode:$retryable")
        }
        fun next() = events.poll(5, TimeUnit.SECONDS)
    }

    @Test fun actualUpgradeReceivesAndSendsText() {
        MockWebServer().use { server ->
            val received = LinkedBlockingQueue<String>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send("hello") }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    received.offer(text)
                    webSocket.close(1000, "done")
                }
            }))
            server.start()
            val events = Events()
            val connection = OkHttpWebSocketTransport().connect(
                WebSocketConfig(server.url("/ws").toString().replace("http:", "ws:"), true, true), events)
            try {
                assertEquals("open", events.next())
                // 验证实际线上请求包含升级头；调试器中的 originalRequest 尚未附加这些头。
                val handshake = server.takeRequest(5, TimeUnit.SECONDS)!!
                assertEquals("GET", handshake.method)
                assertEquals("websocket", handshake.getHeader("Upgrade"))
                assertEquals("Upgrade", handshake.getHeader("Connection"))
                assertEquals("13", handshake.getHeader("Sec-WebSocket-Version"))
                assertFalse(handshake.getHeader("Sec-WebSocket-Key").isNullOrBlank())
                assertEquals("hello", events.next())
                assertTrue(connection.send("client"))
                assertEquals("client", received.poll(5, TimeUnit.SECONDS))
                assertEquals("close:1000", events.next())
            } finally { connection.cancel() }
        }
    }

    @Test fun unauthorizedAndTransientHttpFailuresAreClassified() {
        for ((code, expected) in listOf(200 to "PROTOCOL:200:false", 302 to "PROTOCOL:302:false",
            101 to "PROTOCOL:101:false", 401 to "AUTHENTICATION:401:false",
            403 to "AUTHENTICATION:403:false", 404 to "PROTOCOL:404:false",
            429 to "TRANSPORT:429:true", 503 to "TRANSPORT:503:true")) {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(code))
                server.start()
                val events = Events()
                val connection = OkHttpWebSocketTransport().connect(
                    WebSocketConfig(server.url("/ws").toString().replace("http:", "ws:"), true, true), events)
                try { assertEquals(expected, events.next()) } finally { connection.cancel() }
            }
        }
    }
}
