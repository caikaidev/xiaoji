package com.fuji.xiaoji.websocket

import com.fuji.foundation.websocket.WebSocketMessage
import com.fuji.foundation.websocket.WebSocketSendResult
import com.fuji.foundation.websocket.WebSocketState
import com.fuji.foundation.websocket.WebSocketStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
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
            val connected = try {
                coroutineScope {
                    val waiting = async {
                        withTimeout(CONNECT_WAIT_MS) {
                            state.first {
                                when (it.status) {
                                    WebSocketStatus.STOPPED, WebSocketStatus.DISABLED, WebSocketStatus.NOT_CONFIGURED,
                                    WebSocketStatus.BLOCKED -> throw VoiceServerException("服务器连接未启用或配置异常，请检查设置")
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
                throw VoiceServerException("暂时连不上服务器，请连接恢复后重新说一次")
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

    companion object {
        const val CONNECT_WAIT_MS = 5_000L
        const val RESPONSE_WAIT_MS = 12_000L
    }
}
