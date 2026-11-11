package com.fuji.xiaoji.websocket

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import com.fuji.foundation.websocket.DefaultNetworkMonitor
import com.fuji.foundation.websocket.OkHttpWebSocketTransport
import com.fuji.foundation.websocket.WebSocketConfig
import com.fuji.foundation.websocket.WebSocketManager
import com.fuji.foundation.websocket.WebSocketProblem
import com.fuji.foundation.websocket.WebSocketState
import com.fuji.foundation.websocket.WebSocketStatus
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.voice.ServerTtsPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import kotlinx.coroutines.flow.collect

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
    private val mutableLoginPhase = MutableStateFlow("未开始")
    val loginPhase = mutableLoginPhase.asStateFlow()
    private var running = false
    private var loginJob: Job? = null
    private var receiveJob: Job? = null
    private var ttsPlayer: ServerTtsPlayer? = null
    private val loginClient = OkHttpClient.Builder().followRedirects(false).build()
    private var monitor: DefaultNetworkMonitor? = null

    fun configuration(context: Context): WebSocketConfig {
        val prefs = context.getSharedPreferences("server_websocket", Context.MODE_PRIVATE)
        // 迁移上一版默认地址，避免设备已保存的旧配置覆盖新的服务器地址。
        val savedUrl = prefs.getString("url", BuildConfig.WS_URL).orEmpty()
        val url = if (savedUrl.trimEnd('/', '?') in setOf(
                "ws://2544109d.r7.cpolar.top/app-api/app/ws",
                "ws://475431f.r7.cpolar.top/app-api/app/app",
                "ws://475431f.r7.cpolar.top/app-api/app/ws",
            )) {
            BuildConfig.WS_URL
        } else savedUrl
        return WebSocketConfig(
            url = url,
            enabled = prefs.getBoolean("enabled", BuildConfig.WS_URL.isNotBlank()),
            allowInsecure = prefs.getBoolean("allow_insecure", true),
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
        ttsPlayer = ServerTtsPlayer.create { id, outcome, executed ->
            Timber.tag("WsTts").i("播报状态：id=%d 状态=%s", id, outcome)
            DownlinkDiagnostics.playback(id, outcome, executed)
        }
        val equipCode = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        // 常驻订阅与语音轮次无关，必须在登录、建连之前开始收包。
        receiveJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            messages.collect { message ->
                val receipt = DownlinkDiagnostics.receive(message.text, false, message.connectionId)
                Timber.tag("WsReceive").i("下发诊断：%s", receipt)
                if (receipt.optString("type") == "app" && receipt.optString("cmdType") == "tts") {
                    val id = receipt.getLong("id")
                    val content = AppTtsCommand.content(message.text, equipCode)
                    val validConnection = running && state.value.connectionId == message.connectionId
                    val outcome = when {
                        content == null -> "播报未接受：业务状态、设备 code 或 content 无效（需 1 至 1000 字符）"
                        !validConnection -> "播报未接受：连接已过期"
                        ttsPlayer?.enqueue(id, content) != true -> "播报未接受：队列已满或服务已停止"
                        else -> "播报已排队"
                    }
                    // 排队成功后的状态由播放工作线程发布，避免覆盖正在播放或已完成的状态。
                    if (outcome != "播报已排队") DownlinkDiagnostics.playback(id, outcome, false)
                    Timber.tag("WsTts").i("播报接收：id=%d 字数=%d 结果=%s", id, content?.length ?: 0, outcome)
                }
            }
        }
        applyConfiguration(context)
    }

    private fun applyConfiguration(context: Context) {
        val config = configuration(context)
        mutableLoginPhase.value = "未开始"
        loginJob?.cancel()
        manager.stop()
        if (config.enabled && config.url.isNotBlank() && config.validationError() == null) {
            val app = context.applicationContext
            loginJob = scope.launch {
                val equipCode = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
                if (equipCode.isNullOrBlank()) {
                    mutableLoginPhase.value = "无法获取设备标识"
                    Timber.w("无法获取设备标识，暂停登录")
                    return@launch
                }
                while (running) {
                    try {
                        mutableLoginPhase.value = "正在登录"
                        val token = withContext(Dispatchers.IO) {
                            ServerLoginClient(loginClient).login(BuildConfig.HTTP_URL, equipCode)
                        }
                        val url = ServerLoginClient.authenticatedUrl(config.url, token, equipCode)
                        mutableLoginPhase.value = "登录成功"
                        manager.start(WebSocketConfig(url, config.enabled, config.allowInsecure, config.headers))
                        Timber.i("登录成功，正在建立服务器连接")
                        return@launch
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        mutableLoginPhase.value = if (error is LoginHttpException) "登录失败：HTTP ${error.statusCode}，5 秒后重试"
                            else "登录失败：${error.javaClass.simpleName}，5 秒后重试"
                        if (error is LoginHttpException) {
                            Timber.w("服务器登录失败：HTTP %d，5 秒后重试", error.statusCode)
                        } else {
                            Timber.w("服务器登录失败：%s，5 秒后重试", error.javaClass.simpleName)
                        }
                        delay(5_000)
                    }
                }
            }
        } else {
            manager.start(config)
        }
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
        ttsPlayer?.stop()
        ttsPlayer = null
        mutableLoginPhase.value = "已停止"
        receiveJob?.cancel()
        receiveJob = null
        loginJob?.cancel()
        loginJob = null
        monitor?.stop()
        monitor = null
        manager.stop()
        manager.networkChanged(null)
    }

    fun reconnect(context: Context) {
        if (!running) return
        applyConfiguration(context) // 网络监听注册失败时允许手动重试。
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
