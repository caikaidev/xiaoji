package com.fuji.xiaoji.websocket

import com.fuji.foundation.websocket.WebSocketProblem
import com.fuji.foundation.websocket.WebSocketState
import com.fuji.foundation.websocket.WebSocketStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class WebSocketForegroundRecoveryTest {
    @Test fun `前台恢复只在令牌失败后发起且复用进行中的任务`() {
        val stopped = WebSocketState()
        assertEquals(ForegroundRecovery.NONE, foregroundRecovery(stopped, false, false))
        assertEquals(ForegroundRecovery.FETCH_TOKEN, foregroundRecovery(stopped, false, true))
        assertEquals(ForegroundRecovery.NONE, foregroundRecovery(stopped, true, true))
    }

    @Test fun `重连退避可立即恢复且连接中不再重试`() {
        val waiting = WebSocketState(WebSocketStatus.RETRY_WAIT, WebSocketProblem.TRANSPORT)
        assertEquals(ForegroundRecovery.ACCELERATE_SOCKET, foregroundRecovery(waiting, false, false))
        for (status in listOf(WebSocketStatus.CONNECTING, WebSocketStatus.CONNECTED,
            WebSocketStatus.DISABLED, WebSocketStatus.NOT_CONFIGURED, WebSocketStatus.WAITING_NETWORK)) {
            assertEquals(ForegroundRecovery.NONE, foregroundRecovery(WebSocketState(status), false, false))
        }
    }

    @Test fun `区分鉴权失败 网络监听失败与无效配置`() {
        val blocked = WebSocketState(WebSocketStatus.BLOCKED)
        for (problem in listOf(WebSocketProblem.AUTHENTICATION, WebSocketProblem.NETWORK_MONITOR)) {
            assertEquals(ForegroundRecovery.FETCH_TOKEN,
                foregroundRecovery(blocked.copy(problem = problem), false, false))
        }
        assertEquals(ForegroundRecovery.RETRY_SOCKET,
            foregroundRecovery(blocked.copy(problem = WebSocketProblem.PROTOCOL), false, false))
        assertEquals(ForegroundRecovery.NONE,
            foregroundRecovery(blocked.copy(problem = WebSocketProblem.CONFIGURATION), false, false))
    }
}
