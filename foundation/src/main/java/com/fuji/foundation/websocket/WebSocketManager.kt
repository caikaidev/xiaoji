package com.fuji.foundation.websocket

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * 所有入口及底层回调均由同一把锁串行化；每次连接有独立代次，旧回调不能影响新连接。
 * scope 由宿主持有。stop 会清理所有定时任务和连接，后续可以重新 start。
 */
class WebSocketManager(
    private val transport: WebSocketTransport,
    private val scope: CoroutineScope,
    private val elapsedMillis: () -> Long,
    private val jitter: (Long) -> Long = { Random.nextLong(it / 2, it + 1) },
    private val diagnostic: (WebSocketState) -> Unit = {},
) {
    private val mutableState = MutableStateFlow(WebSocketState())
    val state = mutableState.asStateFlow()
    // 只转发当前会话的即时消息；无订阅者不缓存，慢消费者最多积压 32 条。
    private val mutableMessages = MutableSharedFlow<WebSocketMessage>(
        extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.SUSPEND,
    )
    val messages = mutableMessages.asSharedFlow().filter {
        it.connectionId == state.value.connectionId && state.value.status == WebSocketStatus.CONNECTED
    }
    private var config = WebSocketConfig()
    private var running = false
    private var networkKey: String? = null
    private var monitorFailed = false
    private var blocked = false
    private var generation = 0L
    private var attempt = 0
    private var socket: WebSocketTransport.Connection? = null
    private var timer: Job? = null
    private var openedAt: Long? = null

    @Synchronized fun start(newConfig: WebSocketConfig) {
        if (running && config.sameAs(newConfig)) return
        invalidate()
        config = newConfig
        running = true
        blocked = false
        attempt = 0
        reconcile()
    }

    @Synchronized fun stop() {
        running = false
        blocked = false
        attempt = 0
        invalidate()
        publish(WebSocketStatus.STOPPED)
    }

    /** key 为默认网络标识；null 表示无可用默认网络，切换网络会淘汰旧连接。 */
    @Synchronized fun networkChanged(key: String?) {
        if (networkKey == key && !monitorFailed) return
        networkKey = key
        monitorFailed = false
        invalidate()
        if (!blocked) reconcile()
    }

    @Synchronized fun networkMonitorFailed() {
        monitorFailed = true
        networkKey = null
        invalidate()
        if (running) publish(WebSocketStatus.BLOCKED, WebSocketProblem.NETWORK_MONITOR)
    }

    @Synchronized fun reconnect() {
        if (!running) return
        invalidate()
        blocked = false
        attempt = 0
        reconcile()
    }

    /** 用户即将使用连接时跳过退避等待；保留正在连接的会话和需要人工处理的阻断状态。 */
    @Synchronized fun ensureConnected() {
        if (!running || blocked || state.value.status != WebSocketStatus.RETRY_WAIT) return
        invalidate()
        // 不清空失败次数，立即重连若再次失败仍按原退避进度恢复后台重试。
        reconcile()
    }

    @Synchronized fun send(text: String, expectedConnectionId: Long? = null): WebSocketSendResult {
        if (expectedConnectionId != null && state.value.connectionId != expectedConnectionId) {
            return WebSocketSendResult.NOT_CONNECTED
        }
        val current = socket ?: return WebSocketSendResult.NOT_CONNECTED
        if (state.value.status != WebSocketStatus.CONNECTED) return WebSocketSendResult.NOT_CONNECTED
        val size = text.toByteArray(Charsets.UTF_8).size
        if (size > MAX_MESSAGE_BYTES) return WebSocketSendResult.TOO_LARGE
        if (current.queueSize() + size > MAX_QUEUE_BYTES) return WebSocketSendResult.BACKPRESSURE
        // ACCEPTED 仅表示进入传输队列，不代表服务端已处理；不自动重发。
        return if (current.send(text)) WebSocketSendResult.ACCEPTED else {
            failed(WebSocketProblem.TRANSPORT)
            WebSocketSendResult.NOT_CONNECTED
        }
    }

    private fun reconcile() {
        when {
            !running -> publish(WebSocketStatus.STOPPED)
            !config.enabled -> publish(WebSocketStatus.DISABLED)
            config.url.isBlank() -> publish(WebSocketStatus.NOT_CONFIGURED)
            config.validationError() != null -> {
                blocked = true
                publish(WebSocketStatus.BLOCKED, WebSocketProblem.CONFIGURATION)
            }
            monitorFailed -> publish(WebSocketStatus.BLOCKED, WebSocketProblem.NETWORK_MONITOR)
            networkKey == null -> publish(WebSocketStatus.WAITING_NETWORK)
            !blocked -> connect()
        }
    }

    private fun connect() {
        val id = ++generation
        publish(WebSocketStatus.CONNECTING)
        val listener = object : WebSocketTransport.Listener {
            override fun onOpen() = synchronized(this@WebSocketManager) {
                if (id != generation || state.value.status != WebSocketStatus.CONNECTING) return@synchronized
                timer?.cancel()
                timer = null
                openedAt = elapsedMillis()
                publish(WebSocketStatus.CONNECTED)
            }
            override fun onText(text: String) = synchronized(this@WebSocketManager) {
                if (id != generation || state.value.status != WebSocketStatus.CONNECTED) return@synchronized
                val dropped = text.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_BYTES ||
                    mutableMessages.subscriptionCount.value == 0 || !mutableMessages.tryEmit(WebSocketMessage(id, text))
                val old = state.value
                mutableState.value = old.copy(
                    lastMessageAtMillis = elapsedMillis(),
                    receivedMessages = old.receivedMessages + 1,
                    droppedMessages = old.droppedMessages + if (dropped) 1 else 0,
                )
            }
            override fun onUnsupportedMessage() = synchronized(this@WebSocketManager) {
                if (id != generation) return@synchronized
                mutableState.value = state.value.copy(droppedMessages = state.value.droppedMessages + 1)
            }
            override fun onClosed(code: Int) = synchronized(this@WebSocketManager) {
                if (id != generation) return@synchronized
                failed(WebSocketProblem.REMOTE_CLOSE, closeCode = code,
                    retryable = code !in setOf(1002, 1003, 1007, 1008, 1009, 1010))
            }
            override fun onFailure(problem: WebSocketProblem, httpCode: Int?, retryable: Boolean) =
                synchronized(this@WebSocketManager) {
                    if (id != generation) return@synchronized
                    failed(problem, httpCode, retryable = retryable)
                }
        }
        try {
            val connection = transport.connect(config, listener)
            if (id != generation) {
                connection.cancel()
                return
            }
            socket = connection
            if (state.value.status == WebSocketStatus.CONNECTING) timer = scope.launch {
                delay(HANDSHAKE_TIMEOUT_MILLIS)
                synchronized(this@WebSocketManager) {
                    if (id == generation && state.value.status == WebSocketStatus.CONNECTING) {
                        failed(WebSocketProblem.TIMEOUT)
                    }
                }
            }
        } catch (_: IllegalArgumentException) {
            failed(WebSocketProblem.CONFIGURATION, retryable = false)
        } catch (_: Exception) {
            failed(WebSocketProblem.TRANSPORT)
        }
    }

    private fun failed(
        problem: WebSocketProblem,
        httpCode: Int? = null,
        closeCode: Int? = null,
        retryable: Boolean = true,
    ) {
        // 只有稳定运行满一分钟才重置退避；避免连上即断造成重连风暴。
        if (openedAt?.let { elapsedMillis() - it >= STABLE_CONNECTION_MILLIS } == true) attempt = 0
        invalidate()
        if (!retryable) {
            blocked = true
            publish(WebSocketStatus.BLOCKED, problem, httpCode = httpCode, closeCode = closeCode)
            return
        }
        if (!running || networkKey == null) {
            reconcile()
            return
        }
        attempt = (attempt + 1).coerceAtMost(30)
        val ceiling = (2_000L shl (attempt - 1).coerceAtMost(5)).coerceAtMost(60_000L)
        val wait = jitter(ceiling).coerceIn(ceiling / 2, ceiling)
        publish(WebSocketStatus.RETRY_WAIT, problem, wait, httpCode, closeCode)
        val id = generation
        timer = scope.launch {
            delay(wait)
            synchronized(this@WebSocketManager) {
                if (id == generation && running && !blocked) {
                    timer = null
                    reconcile()
                }
            }
        }
    }

    private fun invalidate() {
        generation++
        timer?.cancel()
        timer = null
        val old = socket
        socket = null
        openedAt = null
        // 立即销毁旧连接，确保停止/切换配置后不会继续发送排队中的旧指令。
        old?.cancel()
    }

    private fun publish(
        status: WebSocketStatus,
        problem: WebSocketProblem = WebSocketProblem.NONE,
        wait: Long = 0,
        httpCode: Int? = null,
        closeCode: Int? = null,
    ) {
        mutableState.value = state.value.copy(
            status = status, problem = problem, connectionId = generation,
            retryAttempt = attempt, retryDelayMillis = wait, connectedAtMillis = openedAt,
            httpCode = httpCode, closeCode = closeCode,
        )
        diagnostic(state.value)
    }

    companion object {
        const val HANDSHAKE_TIMEOUT_MILLIS = 15_000L
        const val STABLE_CONNECTION_MILLIS = 60_000L
        const val MAX_MESSAGE_BYTES = 64 * 1024
        const val MAX_QUEUE_BYTES = 256 * 1024L
    }
}
