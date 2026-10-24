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
                override fun onMessage(webSocket: WebSocket, text: String) { received.offer(text) }
            }))
            server.start()
            val events = Events()
            val connection = OkHttpWebSocketTransport().connect(
                WebSocketConfig(server.url("/ws").toString().replace("http:", "ws:"), true, true), events)
            try {
                assertEquals("open", events.next())
                assertEquals("hello", events.next())
                assertTrue(connection.send("client"))
                assertEquals("client", received.poll(5, TimeUnit.SECONDS))
            } finally { connection.cancel() }
        }
    }

    @Test fun unauthorizedAndTransientHttpFailuresAreClassified() {
        for ((code, expected) in listOf(401 to "AUTHENTICATION:401:false",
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
