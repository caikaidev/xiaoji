package com.fuji.foundation.websocket

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.net.ProtocolException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class OkHttpWebSocketTransport : WebSocketTransport {
    // 独立客户端，不修改语音 SDK / 普通 HTTP 请求的超时策略。
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    override fun connect(config: WebSocketConfig, listener: WebSocketTransport.Listener): WebSocketTransport.Connection {
        val request = Request.Builder().url(config.url).apply {
            config.headers.forEach { (name, value) -> header(name, value) }
        }.build()
        val socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen()
            override fun onMessage(webSocket: WebSocket, text: String) = listener.onText(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = listener.onUnsupportedMessage()
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // 对端已声明关闭，不再等待其无限期完成关闭握手；管理器随即回收连接。
                webSocket.close(if (code == 1005) 1000 else code, null)
                listener.onClosed(code)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.onClosed(code)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                response?.close()
                val tls = generateSequence(t) { it.cause }.take(8).any {
                    it is SSLHandshakeException || it is SSLPeerUnverifiedException || it is CertificateException
                }
                val permanentHttp = code != null && code in 200..499 && code !in setOf(408, 429)
                val protocol = t is ProtocolException && (code == null || code < 500 && code !in setOf(408, 429))
                val problem = when {
                    tls -> WebSocketProblem.TLS
                    code == 401 || code == 403 -> WebSocketProblem.AUTHENTICATION
                    permanentHttp || protocol -> WebSocketProblem.PROTOCOL
                    else -> WebSocketProblem.TRANSPORT
                }
                // 不透传异常 message / 服务端 reason，可能包含 URL、Token 或业务消息。
                listener.onFailure(problem, code, !tls && !permanentHttp && !protocol)
            }
        })
        return object : WebSocketTransport.Connection {
            override fun send(text: String) = socket.send(text)
            override fun queueSize() = socket.queueSize()
            override fun cancel() = socket.cancel()
        }
    }
}
