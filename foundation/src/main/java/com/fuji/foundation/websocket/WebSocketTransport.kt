package com.fuji.foundation.websocket

/** 底层只负责一次连接；重试、生命周期及并发保护由管理器统一处理。 */
interface WebSocketTransport {
    fun connect(config: WebSocketConfig, listener: Listener): Connection

    interface Connection {
        fun send(text: String): Boolean
        fun queueSize(): Long
        fun cancel()
    }

    interface Listener {
        fun onOpen()
        fun onText(text: String)
        fun onUnsupportedMessage()
        fun onClosed(code: Int)
        fun onFailure(problem: WebSocketProblem, httpCode: Int? = null, retryable: Boolean = true)
    }
}
