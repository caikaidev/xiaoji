package com.fuji.xiaoji.websocket

import com.fuji.foundation.websocket.WebSocketMessage
import com.fuji.foundation.websocket.WebSocketManager
import com.fuji.foundation.websocket.WebSocketProblem
import com.fuji.foundation.websocket.WebSocketSendResult
import com.fuji.foundation.websocket.WebSocketState
import com.fuji.foundation.websocket.WebSocketStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.selects.select
import java.util.UUID

/** 一次语音请求只投递一次；响应与请求 ID、连接代次和配置版本同时绑定。 */
class VoiceServerClient(
    private val state: StateFlow<WebSocketState>,
    private val messages: Flow<WebSocketMessage>,
    private val revision: StateFlow<Long>,
    private val send: (String, Long) -> WebSocketSendResult,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val wallTime: () -> Long = System::currentTimeMillis,
    private val ensureConnected: () -> Unit = {},
) {
    data class Reply(val decision: VoiceServerProtocol.Decision, val connectionId: Long, val revision: Long)

    suspend fun request(text: String, expectedRevision: Long): Reply = coroutineScope {
        val id = newId()
        val payload = VoiceServerProtocol.request(id, text, wallTime())
        val result = CompletableDeferred<Reply>()
        val configWatch = launch(start = CoroutineStart.UNDISPATCHED) {
            revision.collect {
                if (it != expectedRevision) result.completeExceptionally(VoiceServerException("连接配置已变更，本轮语音已取消"))
            }
        }
        var receiver: kotlinx.coroutines.Job? = null
        var connectionWatch: kotlinx.coroutines.Job? = null
        try {
            if (revision.value != expectedRevision) throw VoiceServerException("连接配置已变更，请重新说一次")
            currentCoroutineContext().ensureActive()
            // 此时语音尚未投递，允许加速断线恢复；已连接或正在握手时不重建连接。
            ensureConnected()
            val connected = try {
                coroutineScope {
                    val waiting = async {
                        withTimeout(CONNECT_WAIT_MS) {
                            state.first {
                                when (it.status) {
                                    WebSocketStatus.STOPPED -> throw VoiceServerException("语音服务尚未启动，请重新打开小集")
                                    WebSocketStatus.DISABLED -> throw VoiceServerException("WS 连接开关已关闭，请先在设置中启用")
                                    WebSocketStatus.NOT_CONFIGURED -> throw VoiceServerException("请先在设置中配置服务器地址")
                                    WebSocketStatus.BLOCKED -> throw VoiceServerException(blockedMessage(it.problem))
                                    else -> it.status == WebSocketStatus.CONNECTED
                                }
                            }
                        }
                    }
                    try {
                        select<WebSocketState> {
                            waiting.onAwait { it }
                            result.onAwait { throw VoiceServerException("本轮请求已取消") }
                        }
                    } finally { waiting.cancel() }
                }
            } catch (_: TimeoutCancellationException) {
                val message = if (state.value.status == WebSocketStatus.WAITING_NETWORK) {
                    "当前没有可用网络，请恢复网络后重新说一次"
                } else {
                    "暂时连不上服务器，请连接恢复后重新说一次"
                }
                throw VoiceServerException(message)
            }
            if (result.isCompleted) return@coroutineScope result.await()
            val connectionId = connected.connectionId
            // 先订阅再发送，防止极快的服务端响应在订阅前被丢弃。
            receiver = launch(start = CoroutineStart.UNDISPATCHED) {
                messages.collect { message ->
                    if (message.connectionId == connectionId && !result.isCompleted) {
                        try {
                            VoiceServerProtocol.response(message.text, id)?.let {
                                result.complete(Reply(it, connectionId, expectedRevision))
                            }
                        } catch (e: VoiceServerException) { result.completeExceptionally(e) }
                    }
                }
            }
            connectionWatch = launch(start = CoroutineStart.UNDISPATCHED) {
                state.collect {
                    if (it.status != WebSocketStatus.CONNECTED || it.connectionId != connectionId) {
                        result.completeExceptionally(VoiceServerException("服务器连接已断开，本轮未重发，请重新说一次"))
                    }
                }
            }
            if (result.isCompleted) return@coroutineScope result.await()
            if (revision.value != expectedRevision || send(payload, connectionId) != WebSocketSendResult.ACCEPTED) {
                throw VoiceServerException("语音请求未发送成功，请稍后重试")
            }
            try {
                withTimeout(RESPONSE_WAIT_MS) { result.await() }
            } catch (_: TimeoutCancellationException) {
                throw VoiceServerException("服务器响应超时，请重新说一次")
            }
        } finally {
            receiver?.cancel()
            connectionWatch?.cancel()
            configWatch.cancel()
            result.cancel()
        }
    }

    fun isCurrent(reply: Reply): Boolean {
        val current = state.value
        return revision.value == reply.revision && current.status == WebSocketStatus.CONNECTED &&
            current.connectionId == reply.connectionId
    }

    private fun blockedMessage(problem: WebSocketProblem): String = when (problem) {
        WebSocketProblem.AUTHENTICATION -> "服务器拒绝授权，请检查连接凭据后手动重连"
        WebSocketProblem.TLS -> "服务器安全连接校验失败，请检查证书或服务器配置"
        WebSocketProblem.PROTOCOL -> "服务器地址或连接协议不匹配，请检查设置"
        WebSocketProblem.CONFIGURATION -> "服务器连接配置异常，请检查设置"
        WebSocketProblem.NETWORK_MONITOR -> "无法监听网络状态，请在设置中重试连接"
        else -> "服务器连接已暂停，请检查设置或手动重连"
    }

    companion object {
        // 给正在建立的连接完整的握手时间，避免语音先于底层握手超时报错。
        const val CONNECT_WAIT_MS = WebSocketManager.HANDSHAKE_TIMEOUT_MILLIS + 1_000L
        const val RESPONSE_WAIT_MS = 12_000L
    }
}
