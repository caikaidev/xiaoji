package com.fuji.xiaoji.websocket

import com.fuji.foundation.websocket.WebSocketProblem
import com.fuji.foundation.websocket.WebSocketState
import com.fuji.foundation.websocket.WebSocketStatus

internal enum class ForegroundRecovery { NONE, FETCH_TOKEN, ACCELERATE_SOCKET, RETRY_SOCKET }

internal fun foregroundRecovery(
    state: WebSocketState,
    tokenInProgress: Boolean,
    tokenFailed: Boolean,
): ForegroundRecovery {
    // 取令牌阶段 WS 尚未启动；STOPPED 只在上一轮取令牌确实失败后恢复。
    if (tokenInProgress) return ForegroundRecovery.NONE
    return when (state.status) {
        WebSocketStatus.STOPPED -> if (tokenFailed) ForegroundRecovery.FETCH_TOKEN else ForegroundRecovery.NONE
        WebSocketStatus.RETRY_WAIT -> ForegroundRecovery.ACCELERATE_SOCKET
        WebSocketStatus.BLOCKED -> when (state.problem) {
            WebSocketProblem.AUTHENTICATION, WebSocketProblem.NETWORK_MONITOR -> ForegroundRecovery.FETCH_TOKEN
            WebSocketProblem.CONFIGURATION -> ForegroundRecovery.NONE
            else -> ForegroundRecovery.RETRY_SOCKET
        }
        else -> ForegroundRecovery.NONE
    }
}
