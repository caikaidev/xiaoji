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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collect

/** 由 XiaojiService 持有运行权；Activity / WebView 只能观察，不自行创建连接。 */
object ServerWebSocket {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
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
    private var heartbeatJob: Job? = null
    private var authJob: Job? = null
    private val authRefresh = AuthRefreshPolicy()
    @Volatile private var codec = ServerPacketCodec.webSocket()
    private var activePacketMode = "JSON"
    private val commandLedger = CommandLedger()
    private var deviceCode = ""
    private data class PendingCommand(val command: AppCommandProtocol.Command, val connectionId: Long)
    private val pendingCommands = java.util.concurrent.ConcurrentHashMap<Long, PendingCommand>()
    private var commandQueue: kotlinx.coroutines.channels.Channel<Triple<Long, Long, AppCommandProtocol.Command>>? = null
    private var commandJob: Job? = null
    private var ttsPlayer: ServerTtsPlayer? = null
    private val loginClient = OkHttpClient.Builder().followRedirects(false).build()
    private var monitor: DefaultNetworkMonitor? = null

    /** 独立于 ws/wss 传输协议的业务报文开关，测试阶段默认关闭 SM4，已保存的选择保持不变。 */
    fun encryptionEnabled(context: Context): Boolean =
        context.getSharedPreferences("server_websocket", Context.MODE_PRIVATE).getBoolean("sm4_enabled", false)

    fun packetModeLabel(context: Context): String = if (encryptionEnabled(context)) "SM4 加密" else "明文 JSON"

    fun setEncryptionEnabled(context: Context, enabled: Boolean) {
        if (encryptionEnabled(context) == enabled) return
        context.getSharedPreferences("server_websocket", Context.MODE_PRIVATE).edit()
            .putBoolean("sm4_enabled", enabled).apply()
        mutableRevision.value++
        VoiceController.cancelPanel()
        Timber.tag("WsDiag").i("WS 业务报文模式切换：%s", if (enabled) "SM4" else "JSON")
        if (running) applyConfiguration(context.applicationContext)
    }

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
        ttsPlayer = ServerTtsPlayer.create(context) { id, outcome, executed ->
            Timber.tag("WsTts").i("播报状态：id=%d 状态=%s", id, outcome)
            reportCommand(id, outcome, executed,
                outcome == "播放完成" || outcome.startsWith("播报失败") || outcome == "播放已取消")
        }
        val equipCode = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        deviceCode = equipCode
        val executor = AppCommandExecutor(context)
        val queue = kotlinx.coroutines.channels.Channel<Triple<Long, Long, AppCommandProtocol.Command>>(16)
        commandQueue = queue
        commandJob = scope.launch {
            for ((id, connectionId, command) in queue) {
                try {
                    check(running && state.value.status == WebSocketStatus.CONNECTED && state.value.connectionId == connectionId) {
                        "指令连接已失效"
                    }
                    check(VoiceRequestTracker.shared.canExecute(command.requestId)) { "语音请求已取消或超时" }
                    check(!com.fuji.foundation.update.RequiredUpdate.required.value) { "请先完成强制更新" }
                    if (command.type == "tts") {
                        check(ttsPlayer?.enqueue(id, command.value) {
                            running && state.value.status == WebSocketStatus.CONNECTED && state.value.connectionId == connectionId &&
                                VoiceRequestTracker.shared.canExecute(command.requestId) && !com.fuji.foundation.update.RequiredUpdate.required.value
                        } == true) { "播报队列已满" }
                    } else {
                        reportCommand(id, "正在执行", false, false)
                        val outcome = executor.execute(command)
                        reportCommand(id, outcome, true, true)
                    }
                } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                    reportCommand(id, "执行失败：设备响应超时", false, true)
                } catch (cancelled: CancellationException) {
                    reportCommand(id, "执行已取消", false, true)
                    throw cancelled
                } catch (error: Exception) {
                    reportCommand(id, "执行失败：${error.message ?: error.javaClass.simpleName}", false, true)
                }
            }
        }
        // 常驻订阅与语音轮次无关，必须在登录、建连之前开始收包。
        receiveJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            messages.collect { message ->
                val plain = try { codec.decode(message.text) } catch (error: Exception) {
                    val shape = WsDecodeDiagnostics.describe(message.text)
                    // 解码器抛出的原因均为固定校验文案，不包含报文或密钥；传入异常保留完整堆栈。
                    Timber.tag("WsReceive").w(error,
                        "WS 报文解码失败：connectionId=%d codec=%s %s reason=%s",
                        message.connectionId, activePacketMode, shape, error.message ?: error.javaClass.simpleName)
                    DownlinkDiagnostics.decodeFailure(message.text, message.connectionId, error, activePacketMode)
                    return@collect
                }
                val receipt = DownlinkDiagnostics.receive(plain, false, message.connectionId)
                Timber.tag("WsReceive").i("下发诊断：%s", receipt)
                if (receipt.optString("cmdType") in setOf("keep_alived", "command_result")) return@collect
                val id = receipt.getLong("id")
                try {
                    val command = AppCommandProtocol.parse(plain, equipCode, System.currentTimeMillis())
                    if (command.deduplicate && !commandLedger.claim(command.id, System.currentTimeMillis())) {
                        DownlinkDiagnostics.playback(id, "重复指令，未重复执行", false)
                        return@collect
                    }
                    check(VoiceRequestTracker.shared.canExecute(command.requestId)) { "语音请求已取消或超时" }
                    pendingCommands[id] = PendingCommand(command, message.connectionId)
                    VoiceRequestTracker.shared.received(command.requestId, command.id)
                    reportCommand(id, "指令已接受", false, false)
                    if (!queue.trySend(Triple(id, message.connectionId, command)).isSuccess)
                        reportCommand(id, "执行失败：指令队列已满", false, true)
                } catch (error: Exception) {
                    DownlinkDiagnostics.playback(id, "指令拒绝：${if (error is IllegalArgumentException) error.message else "报文格式无效"}", false)
                }
            }
        }
        heartbeatJob = scope.launch {
            state.map { it.status to it.connectionId }.distinctUntilChanged().collectLatest { (status, id) ->
                if (status == WebSocketStatus.CONNECTED) {
                    try {
                        BusinessHeartbeat(equipCode, BuildConfig.VERSION_NAME).run { packet ->
                            val accepted = send(packet, id) == com.fuji.foundation.websocket.WebSocketSendResult.ACCEPTED
                            Timber.tag("WsHeartbeat").i("业务心跳：连接=%d 已发送=%s", id, accepted)
                            if (!accepted && state.value.connectionId == id) manager.reconnect()
                            accepted
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        Timber.tag("WsHeartbeat").w("业务心跳配置错误：%s", error.javaClass.simpleName)
                        mutableLoginPhase.value = "业务报文配置错误，请检查加密设置"
                        manager.stop()
                    }
                }
            }
        }
        authJob = scope.launch {
            state.map { Triple(it.status, it.problem, it.connectionId) }.distinctUntilChanged()
                .collectLatest { (status, problem, _) ->
                    if (status == WebSocketStatus.BLOCKED && problem == WebSocketProblem.AUTHENTICATION) {
                        val wait = authRefresh.nextDelay()
                        mutableLoginPhase.value = "登录已失效，${wait / 1000} 秒后重新登录"
                        delay(wait)
                        if (running) applyConfiguration(context.applicationContext)
                    } else if (status == WebSocketStatus.CONNECTED) {
                        delay(60_000)
                        authRefresh.stable()
                    }
                }
        }
        applyConfiguration(context)
    }

    private fun reportCommand(id: Long, outcome: String, executed: Boolean, terminal: Boolean) {
        DownlinkDiagnostics.playback(id, outcome, executed)
        val pending = if (terminal) pendingCommands.remove(id) else pendingCommands[id]
        Timber.tag("WsCommand").i("指令结果：id=%d type=%s executed=%s outcome=%s", id, pending?.command?.type, executed, outcome)
        if (terminal && pending != null) VoiceRequestTracker.shared.finished(pending.command.requestId, outcome, executed)
        if (terminal && pending != null && BuildConfig.WS_COMMAND_ACK) {
            val data = org.json.JSONObject().put("type", "app").put("cmdType", "command_result")
                .put("equipCode", deviceCode).put("version", BuildConfig.VERSION_NAME)
                .put("messageId", pending.command.id).put("requestId", pending.command.requestId)
                .put("executed", executed).put("outcome", outcome).put("timestamp", System.currentTimeMillis())
            val packet = org.json.JSONObject().put("code", 0).put("msg", "success").put("data", data)
            runCatching { send(packet.toString(), pending.connectionId) }.onFailure {
                Timber.tag("WsCommand").w("指令回执未发送：%s", it.javaClass.simpleName)
            }
        }
    }

    private fun applyConfiguration(context: Context) {
        val config = configuration(context)
        mutableLoginPhase.value = "未开始"
        loginJob?.cancel()
        manager.stop()
        val encrypted = encryptionEnabled(context)
        codec = ServerPacketCodec.webSocket(encrypted = encrypted)
        activePacketMode = if (encrypted) "SM4/ECB/PKCS7" else "JSON"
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
        commandQueue?.cancel()
        commandQueue = null
        commandJob?.cancel()
        commandJob = null
        pendingCommands.keys.toList().forEach { reportCommand(it, "服务停止，执行已取消", false, true) }
        authJob?.cancel()
        authJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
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

    fun send(text: String, expectedConnectionId: Long? = null) = manager.send(codec.encode(text), expectedConnectionId)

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
