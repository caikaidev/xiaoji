package com.fuji.foundation.websocket

import java.net.URI

/** 不输出地址、查询参数或鉴权头，避免签名 URL / Token 进入日志。 */
class WebSocketConfig(
    val url: String = "",
    val enabled: Boolean = false,
    val allowInsecure: Boolean = false,
    headers: Map<String, String> = emptyMap(),
) {
    val headers: Map<String, String> = headers.toMap()

    fun validationError(): String? {
        if (url.isBlank()) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return "地址格式无效"
        if (uri.scheme !in setOf("ws", "wss") || uri.host.isNullOrBlank()) return "请输入完整的 ws:// 或 wss:// 地址"
        if (uri.scheme == "ws" && !allowInsecure) return "明文 ws 仅用于受信任的局域网测试，请明确允许"
        if (uri.rawUserInfo != null || uri.rawFragment != null) return "地址不支持用户名密码或片段"
        if (uri.port != -1 && uri.port !in 1..65535) return "端口无效"
        if (headers.any { (key, value) ->
                key.isBlank() || key.any { it <= ' ' || it >= '\u007f' } ||
                    value.any { it < ' ' || it >= '\u007f' }
            }) return "鉴权头格式无效"
        return null
    }

    fun sameAs(other: WebSocketConfig) = url == other.url && enabled == other.enabled &&
        allowInsecure == other.allowInsecure && headers == other.headers

    override fun toString() = "WebSocketConfig(enabled=$enabled, configured=${url.isNotBlank()})"
}

enum class WebSocketStatus { STOPPED, DISABLED, NOT_CONFIGURED, WAITING_NETWORK, CONNECTING, CONNECTED, RETRY_WAIT, BLOCKED }
enum class WebSocketProblem { NONE, CONFIGURATION, AUTHENTICATION, TLS, PROTOCOL, NETWORK_MONITOR, TRANSPORT, TIMEOUT, REMOTE_CLOSE }

data class WebSocketState(
    val status: WebSocketStatus = WebSocketStatus.STOPPED,
    val problem: WebSocketProblem = WebSocketProblem.NONE,
    val connectionId: Long = 0,
    val retryAttempt: Int = 0,
    val retryDelayMillis: Long = 0,
    val connectedAtMillis: Long? = null,
    val lastMessageAtMillis: Long? = null,
    val receivedMessages: Long = 0,
    val droppedMessages: Long = 0,
    val httpCode: Int? = null,
    val closeCode: Int? = null,
)

enum class WebSocketSendResult { ACCEPTED, NOT_CONNECTED, TOO_LARGE, BACKPRESSURE }

data class WebSocketMessage(val connectionId: Long, val text: String)
