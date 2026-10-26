package com.fuji.xiaoji.websocket

import android.content.Context
import android.os.SystemClock
import com.fuji.foundation.websocket.DefaultNetworkMonitor
import com.fuji.foundation.websocket.OkHttpWebSocketTransport
import com.fuji.foundation.websocket.WebSocketConfig
import com.fuji.foundation.websocket.WebSocketManager
import com.fuji.foundation.websocket.WebSocketProblem
import com.fuji.foundation.websocket.WebSocketState
import com.fuji.foundation.websocket.WebSocketStatus
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.voice.VoiceController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/** 由 XiaojiService 持有运行权；Activity / WebView 只能观察，不自行创建连接。 */
object ServerWebSocket {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val manager = WebSocketManager(
        OkHttpWebSocketTransport(), scope, SystemClock::elapsedRealtime,
        diagnostic = {
            Timber.tag("WsDiag").i(
                "state=%s generation=%d problem=%s attempt=%d retryMs=%d http=%s close=%s",
                it.status, it.connectionId, it.problem, it.retryAttempt, it.retryDelayMillis,
                it.httpCode, it.closeCode,
            )
        },
    )
    val state = manager.state
    val messages = manager.messages
    private val mutableRevision = MutableStateFlow(0L)
    val revision = mutableRevision.asStateFlow()
    private var running = false
    private var monitor: DefaultNetworkMonitor? = null

    fun configuration(context: Context): WebSocketConfig {
        val prefs = context.getSharedPreferences("server_websocket", Context.MODE_PRIVATE)
        return WebSocketConfig(
            url = prefs.getString("url", BuildConfig.WS_URL).orEmpty(),
            enabled = prefs.getBoolean("enabled", BuildConfig.WS_URL.isNotBlank()),
            allowInsecure = prefs.getBoolean("allow_insecure", false),
        )
    }

    fun save(context: Context, config: WebSocketConfig) {
        require(config.validationError() == null)
        val changed = !configuration(context).sameAs(config)
        context.getSharedPreferences("server_websocket", Context.MODE_PRIVATE).edit()
            .putString("url", config.url).putBoolean("enabled", config.enabled)
            .putBoolean("allow_insecure", config.allowInsecure).apply()
        if (changed) {
            mutableRevision.value++
            VoiceController.cancelPanel()
        }
        if (running) applyConfiguration(context)
    }

    fun start(context: Context) {
        if (running) return
        running = true
        applyConfiguration(context)
    }

    private fun applyConfiguration(context: Context) {
        val config = configuration(context)
        manager.start(config)
        if (config.enabled && config.url.isNotBlank() && config.validationError() == null) {
            val observer = monitor ?: DefaultNetworkMonitor(context).also { monitor = it }
            observer.start(manager::networkChanged, manager::networkMonitorFailed)
        } else {
            monitor?.stop()
            monitor = null
            manager.networkChanged(null)
        }
    }

    fun stop() {
        mutableRevision.value++
        running = false
        monitor?.stop()
        monitor = null
        manager.stop()
        manager.networkChanged(null)
    }

    fun reconnect(context: Context) {
        if (!running) return
        applyConfiguration(context) // 网络监听注册失败时允许手动重试。
        manager.reconnect()
    }

    /** 唤醒或尚未发送语音时调用；只加速可恢复的断线，不重置健康连接或解除配置阻断。 */
    fun ensureConnected(source: String) {
        val before = state.value
        manager.ensureConnected()
        val after = state.value
        Timber.tag("WsVoiceDiag").i(
            "event=ensure_connection source=%s state=%s next=%s generation=%d attempt=%d",
            source, before.status, after.status, after.connectionId, after.retryAttempt,
        )
    }

    fun send(text: String, expectedConnectionId: Long? = null) = manager.send(text, expectedConnectionId)

    fun statusText(value: WebSocketState = state.value): String {
        val label = when (value.status) {
            WebSocketStatus.STOPPED -> "服务未启动"
            WebSocketStatus.DISABLED -> "已关闭"
            WebSocketStatus.NOT_CONFIGURED -> "未配置地址"
            WebSocketStatus.WAITING_NETWORK -> "等待网络"
            WebSocketStatus.CONNECTING -> "正在连接"
            WebSocketStatus.CONNECTED -> "已连接"
            WebSocketStatus.RETRY_WAIT -> "等待重连（第 ${value.retryAttempt} 次，延迟 ${value.retryDelayMillis / 1000.0} 秒）"
            WebSocketStatus.BLOCKED -> "已暂停，请检查配置或手动重连"
        }
        val reason = when (value.problem) {
            WebSocketProblem.NONE -> ""
            WebSocketProblem.CONFIGURATION -> "请检查连接地址"
            WebSocketProblem.AUTHENTICATION -> "服务器拒绝授权"
            WebSocketProblem.TLS -> "安全连接或证书校验失败"
            WebSocketProblem.PROTOCOL -> "服务器地址或连接协议不匹配"
            WebSocketProblem.NETWORK_MONITOR -> "无法监听网络状态，请重试"
            WebSocketProblem.TRANSPORT -> "连接中断或服务器暂不可用"
            WebSocketProblem.TIMEOUT -> "连接超时"
            WebSocketProblem.REMOTE_CLOSE -> "服务器已关闭连接"
        }
        return "WebSocket：$label" + if (reason.isEmpty()) "" else "\n$reason"
    }
}
