package com.fuji.foundation.websocket

import java.net.URI
import java.net.URISyntaxException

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
        // 校验本身不修改地址；用户输入由设置页清理空白，提示中不能回显凭据。
        val whitespace = url.indexOfFirst { isInputWhitespace(it) }
        if (whitespace >= 0) return "地址第 ${whitespace + 1} 个字符是空格或换行，请删除后重试"
        val invisible = url.indexOfFirst { Character.getType(it) == Character.FORMAT.toInt() }
        if (invisible >= 0) return "地址第 ${invisible + 1} 个字符是不可见字符，请重新输入该位置"
        if (url.first() in "\"'`“”‘’" || url.last() in "\"'`“”‘’") return "请只粘贴地址，不要包含引号或反引号"
        if (url.startsWith("wss：") || url.startsWith("ws：")) return "协议后的冒号请使用英文半角 :"
        val uri = try {
            URI(url)
        } catch (error: URISyntaxException) {
            val position = if (error.index >= 0) "第 ${error.index + 1} 个字符附近" else "中"
            return "地址${position}有非法字符，请检查符号或 % 编码"
        }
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

    companion object {
        private fun isInputWhitespace(char: Char) = char.isWhitespace() || char.isISOControl()

        /** 与校验共用字符范围，包含 C0/C1 控制字符；不解码或改写 %20、+ 等有效字符。 */
        fun cleanUrlInput(input: String): String = input.filterNot { isInputWhitespace(it) }

        /** 只记录空白/控制/格式字符的位置和编码，绝不输出地址或令牌字符。 */
        fun inputDiagnostics(input: String): String {
            val unusual = input.withIndex().filter {
                isInputWhitespace(it.value) || Character.getType(it.value) == Character.FORMAT.toInt()
            }
            val samples = unusual.take(8).joinToString(",") {
                "${it.index + 1}:U+${it.value.code.toString(16).uppercase().padStart(4, '0')}"
            }
            return "length=${input.length}, unusual=${unusual.size}, positions=[$samples]"
        }
    }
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
