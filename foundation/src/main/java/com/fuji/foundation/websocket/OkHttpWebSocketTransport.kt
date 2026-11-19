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
import timber.log.Timber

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
        // 保留实际主机、路径和设备参数，仅隐藏鉴权信息。
        val logUrl = request.url.newBuilder().apply {
            request.url.queryParameterNames.filter {
                it.contains("token", true) || it.contains("password", true) ||
                    it.contains("secret", true) || it.contains("key", true) || it.contains("auth", true)
            }.forEach { setQueryParameter(it, "已脱敏") }
            username("")
            password("")
        }.build().toString().replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        Timber.tag("WsConnect").i("开始连接：GET %s", logUrl)
        val socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Timber.tag("WsConnect").i("握手成功：HTTP %d", response.code)
                listener.onOpen()
            }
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
                val reason = when {
                    tls -> "TLS 握手或证书校验失败"
                    code == 401 || code == 403 -> "服务器拒绝鉴权，请检查设备令牌和设备标识"
                    code == 200 -> "预期 HTTP 101 协议升级，实际返回 HTTP 200；请核对 WS 路径及代理 Upgrade 配置"
                    code in listOf(301, 302, 303, 307, 308) -> "服务器返回重定向，WS 不自动跟随跳转"
                    code == 404 -> "服务器未找到 WS 路径，请核对地址和穿透服务"
                    code != null -> "服务器未完成 WebSocket 握手，预期 HTTP 101"
                    t is java.net.UnknownHostException -> "域名解析失败"
                    t is java.net.SocketTimeoutException -> "网络连接或握手超时"
                    t is java.net.ConnectException -> "无法连接服务器，请检查端口和网络"
                    protocol -> "WebSocket 握手响应不符合协议"
                    else -> "连接中断或网络传输失败"
                }
                // 不记录原始异常 message、响应正文和鉴权头，避免泄露令牌。
                val causes = generateSequence(t) { it.cause }.take(8)
                    .joinToString(" -> ") { it.javaClass.simpleName }
                Timber.tag("WsConnect").w(
                    "连接失败：地址=%s HTTP=%s 分类=%s 可重试=%s 异常=%s 原因=%s",
                    logUrl, code, problem, !tls && !permanentHttp && !protocol, causes, reason,
                )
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
