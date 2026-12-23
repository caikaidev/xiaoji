package com.fuji.xiaoji.websocket

import android.content.Context
import android.os.SystemClock
import androidx.annotation.MainThread
import kotlinx.coroutines.async
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.CancellationException
import com.fuji.foundation.websocket.DefaultNetworkMonitor
import com.fuji.foundation.websocket.OkHttpWebSocketTransport
import com.fuji.foundation.websocket.WebSocketConfig
import com.fuji.foundation.websocket.WebSocketManager
import com.fuji.foundation.websocket.WebSocketProblem
import com.fuji.foundation.websocket.WebSocketState
import com.fuji.foundation.websocket.WebSocketStatus
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.device.AppDeviceIdentity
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    private val mutableDeviceTokenStatus = MutableStateFlow("未开始")
    val deviceTokenStatus = mutableDeviceTokenStatus.asStateFlow()
    private var running = false
    private var deviceTokenJob: Job? = null
    private val deviceTokenRequest = Mutex()
    private val connectionExpected = MutableStateFlow(false)
    private val mutableProlongedOutage = MutableStateFlow(false)
    val prolongedOutage = mutableProlongedOutage.asStateFlow()
    private var outageJob: Job? = null
    private var receiveJob: Job? = null
    private var heartbeatJob: Job? = null
    private var authJob: Job? = null
    private var h5TokenJob: Job? = null
    private var h5TokenConnectionId: Long? = null
    private var h5TokenRequest: Deferred<Result<Map<String, String>>>? = null
    private val deviceTokenClient = ServerDeviceTokenClient(onToken = VehiclePlateBinding::schedule)
    private val authRefresh = AuthRefreshPolicy()
    @Volatile private var codec = ServerPacketCodec.webSocket()
    private var activePacketMode = "JSON"
    private val commandLedger = CommandLedger()
    private var deviceCode = ""
    private lateinit var appContext: Context
    private data class PendingCommand(
        val command: AppCommandProtocol.Command,
        val connectionId: Long,
        val simulated: Boolean = false,
    )
    private val pendingCommands = java.util.concurrent.ConcurrentHashMap<Long, PendingCommand>()
    private var commandQueue: kotlinx.coroutines.channels.Channel<Triple<Long, Long, AppCommandProtocol.Command>>? = null
    private var commandJob: Job? = null
    private var ttsPlayer: ServerTtsPlayer? = null
    private var monitor: DefaultNetworkMonitor? = null

    /**
     * TTS 播报携带 listen=true 完成后的拦截钩子（由 XiaojiService 注册）：
     * 返回 true 表示当前处于来电响铃流程并已接管讯飞听写，不再触发普通语音面板。
     */
    @Volatile internal var ttsListenInterceptor: (() -> Boolean)? = null
    @Volatile internal var remoteAnswerHandler: ((RemoteAnswer) -> String)? = null

    internal const val OPEN_APP_TEST_PACKAGE = "com.baidu.BaiduMap"
    internal data class OpenAppTestState(val outcome: String = "", val running: Boolean = false)
    private val mutableOpenAppTestState = MutableStateFlow(OpenAppTestState())
    internal val openAppTestState = mutableOpenAppTestState.asStateFlow()
    internal val openAppTestRunning: Boolean
        get() = openAppTestState.value.running

    /** 设置页固定测试百度地图，复用真实解析、执行和播报队列。 */
    @MainThread
    internal fun testOpenApp(message: String?) {
        check(!openAppTestRunning) { "请等待当前测试结束" }
        check(running) { "语音服务未启动，请先启动语音服务" }
        val queue = checkNotNull(commandQueue) { "指令队列尚未就绪，请稍后重试" }
        val data = org.json.JSONObject()
            .put("type", "app").put("cmdType", "open_app")
            .put("equipCode", deviceCode).put("package", OPEN_APP_TEST_PACKAGE)
            .put("messageId", java.util.UUID.randomUUID().toString())
        if (message != null) data.put("message", message)
        val text = org.json.JSONObject().put("code", 0).put("data", data).toString()
        val command = AppCommandProtocol.parse(text, deviceCode, System.currentTimeMillis())
        val id = DownlinkDiagnostics.receive(text, true, 0L).getLong("id")
        pendingCommands[id] = PendingCommand(command, 0L, simulated = true)
        reportCommand(id, "指令已接受", false, false)
        if (!queue.trySend(Triple(id, 0L, command)).isSuccess) {
            reportCommand(id, "执行失败：指令队列已满", false, true)
        }
    }

    private fun preferences(context: Context) = context.getSharedPreferences(
        if (BuildConfig.PRODUCTION) "prod_server_websocket" else "server_websocket",
        Context.MODE_PRIVATE,
    )

    fun encryptionEnabled(context: Context): Boolean =
        preferences(context).getBoolean("sm4_enabled", false)

    fun packetModeLabel(context: Context): String = if (encryptionEnabled(context)) "SM4 加密" else "明文 JSON"

    fun setEncryptionEnabled(context: Context, enabled: Boolean) {
        if (encryptionEnabled(context) == enabled) return
        preferences(context).edit()
            .putBoolean("sm4_enabled", enabled).apply()
        mutableRevision.value++
        VoiceController.cancelPanel()
        Timber.tag("WsDiag").i("WS 业务报文模式切换：%s", if (enabled) "SM4" else "JSON")
        if (running) applyConfiguration(context.applicationContext)
    }

    fun configuration(context: Context): WebSocketConfig {
        val prefs = preferences(context)
        // 迁移上一版默认地址，避免设备已保存的旧配置覆盖新的服务器地址。
        val savedUrl = prefs.getString("url", null)
        val url = if (!BuildConfig.PRODUCTION && savedUrl.orEmpty().trimEnd('/', '?') in setOf(
                "ws://2544109d.r7.cpolar.top/app-api/app/ws",
                "ws://475431f.r7.cpolar.top/app-api/app/app",
                "ws://475431f.r7.cpolar.top/app-api/app/ws",
                "ws://120.26.47.4:9611/app-api/app/ws",
            )) {
            defaultSocketUrl()
        } else resolveSocketUrl(savedUrl)
        return WebSocketConfig(
            url = url,
            enabled = prefs.getBoolean("enabled", defaultSocketUrl().isNotBlank()),
            allowInsecure = prefs.getBoolean("allow_insecure", true),
        )
    }

    fun save(context: Context, config: WebSocketConfig) {
        require(config.validationError() == null)
        val changed = !configuration(context).sameAs(config)
        preferences(context).edit()
            .putString("url", config.url).putBoolean("enabled", config.enabled)
            .putBoolean("allow_insecure", config.allowInsecure).apply()
        if (changed) {
            mutableRevision.value++
            VoiceController.cancelPanel()
        }
        if (running) applyConfiguration(context)
    }

    fun start(context: Context) {
        appContext = context.applicationContext
        if (running) return
        running = true
        outageJob = scope.launch {
            combine(connectionExpected, state) { expected, current ->
                expected && current.status != WebSocketStatus.CONNECTED
            }.prolongedOutage().collect { overdue ->
                mutableProlongedOutage.value = overdue
                if (overdue) Timber.tag("WsDiag").w("event=prolonged_outage")
            }
        }
        ttsPlayer = ServerTtsPlayer.create(context) { id, outcome, executed ->
            scope.launch {
                val pending = pendingCommands[id]
                val command = pending?.command ?: return@launch
                val type = command.type
                Timber.tag("WsTts").i("播报状态：id=%d 状态=%s listen=%s", id, outcome, command.listen)
                val terminal = outcome == "播放完成" || outcome.startsWith("播报失败") || outcome == "播放已取消"
                if (type == "open_app") {
                    reportCommand(id, "执行失败：应用未安装（提示语：$outcome）", false, terminal)
                } else {
                    reportCommand(id, outcome, executed, terminal)
                    if (outcome == "播放完成" && executed && command.listen && !pending.simulated &&
                        !com.fuji.foundation.update.RequiredUpdate.required.value
                    ) {
                        onTtsListenRequested(id)
                    }
                }
            }
        }
        val equipCode = AppDeviceIdentity.equipCode(context)
        deviceCode = equipCode
        val executor = AppCommandExecutor(context)
        val queue = kotlinx.coroutines.channels.Channel<Triple<Long, Long, AppCommandProtocol.Command>>(16)
        commandQueue = queue
        commandJob = scope.launch {
            for ((id, connectionId, command) in queue) {
                try {
                    check(commandConnectionValid(id, connectionId)) {
                        "指令连接已失效"
                    }
                    check(VoiceRequestTracker.shared.canExecute(command.requestId)) { "语音请求已取消或超时" }
                    check(!com.fuji.foundation.update.RequiredUpdate.required.value) { "请先完成强制更新" }
                    if (command.type == "tts") {
                        check(enqueueSpeech(id, command.value, connectionId, command.requestId)) { "播报队列已满" }
                    } else {
                        reportCommand(id, "正在执行", false, false)
                        val prepared = if (command.type == "open_h5") {
                            val request = ensureH5Token(connectionId)
                            val parameters = try {
                                request.await().getOrElse {
                                    // 不把服务端响应、URL 或 token 放进指令回执与诊断。
                                    if (h5TokenRequest === request) clearH5Token()
                                    error("H5 参数获取失败，请重新下发打开指令")
                                }
                            } catch (cancelled: CancellationException) {
                                coroutineContext.ensureActive()
                                error("H5 参数请求已失效，请重新下发打开指令")
                            }
                            check(running && state.value.status == WebSocketStatus.CONNECTED &&
                                state.value.connectionId == connectionId) { "指令连接已失效" }
                            check(VoiceRequestTracker.shared.canExecute(command.requestId)) { "语音请求已取消或超时" }
                            command.copy(value = ServerDeviceTokenClient.appendToUrl(command.value, parameters))
                        } else command
                        val simulated = pendingCommands[id]?.simulated == true
                        val source = if (simulated) "本地模拟/$id" else "真实 WS/$id"
                        val outcome = executor.execute(prepared, source, simulated = simulated)
                        reportCommand(id, outcome, true, true)
                    }
                } catch (_: ExternalAppLauncher.PackageNotInstalledException) {
                    val message = command.missingAppMessage
                    // 提示语入队时保留关联请求，直到播报结束，避免有效性检查提前丢弃它。
                    when {
                        message == null -> reportCommand(id, "执行失败：应用未安装", false, true)
                        enqueueSpeech(id, message, connectionId, command.requestId) ->
                            reportCommand(id, "应用未安装，等待播报提示语", false, false)
                        else -> reportCommand(id, "执行失败：应用未安装，提示语未能入队", false, true)
                    }
                } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                    reportCommand(id, "执行失败：设备响应超时", false, true)
                } catch (cancelled: CancellationException) {
                    reportCommand(id, "执行已取消", false, true)
                    throw cancelled
                } catch (error: Exception) {
                    Timber.tag("WsCommand").w("event=execution_error id=%d error=%s", id, error.javaClass.simpleName)
                    reportCommand(id, "执行失败：${error.message ?: error.javaClass.simpleName}", false, true)
                }
            }
        }
        // 常驻订阅与语音轮次无关，必须在建连之前开始收包。
        receiveJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            messages.collect { message ->
                val plain = try { codec.decode(message.text) } catch (error: Exception) {
                    val shape = WsDecodeDiagnostics.describe(message.text)
                    // 解码器抛出的原因均为固定校验文案，不包含报文或密钥；传入异常保留完整堆栈。
                    Timber.tag("WsReceive").w(error,
                        "WS 报文解码失败：connectionId=%d codec=%s %s reason=%s",
                        message.connectionId, activePacketMode, shape, error.message ?: error.javaClass.simpleName)
                    val receipt = DownlinkDiagnostics.decodeFailure(message.text, message.connectionId, error, activePacketMode)
                    Timber.tag("WsReceive").w("event=decode_failed receipt=%s", receipt)
                    return@collect
                }
                val receipt = DownlinkDiagnostics.receive(plain, false, message.connectionId)
                Timber.tag("WsReceive").i("event=received receipt=%s", receipt)
                if (receipt.optString("cmdType") in setOf("keep_alived", "command_result")) return@collect
                val id = receipt.getLong("id")
                val dialing = receipt.optString("cmdType").trim() == "call_up"
                if (dialing) Timber.tag("DialDiag").i("source=ws id=%d event=received", id)
                try {
                    val command = AppCommandProtocol.parse(plain, equipCode, System.currentTimeMillis())
                    if (command.type == "operate_camera") {
                        com.fuji.xiaoji.camera.HikLog.i("[真实 WS/$id] 连接=${message.connectionId} 协议通过 ${command.operation}/${command.value}")
                    }
                    if (command.deduplicate && !commandLedger.claim(command.id, System.currentTimeMillis())) {
                        DownlinkDiagnostics.playback(id, "重复指令，未重复执行", false)
                        Timber.tag("WsCommand").i("event=duplicate id=%d", id)
                        if (dialing) Timber.tag("DialDiag").i("source=ws id=%d event=duplicate", id)
                        return@collect
                    }
                    check(VoiceRequestTracker.shared.canExecute(command.requestId)) { "语音请求已取消或超时" }
                    pendingCommands[id] = PendingCommand(command, message.connectionId)
                    VoiceRequestTracker.shared.received(command.requestId, command.id)
                    reportCommand(id, "指令已接受", false, false)
                    // 仅真实 WS 可操作本机来电，在主线程立即处理，避免等待 H5 取令牌。
                    if (command.answer != null) {
                        val outcome = runCatching {
                            check(commandConnectionValid(id, message.connectionId)) { "指令连接已失效" }
                            check(!com.fuji.foundation.update.RequiredUpdate.required.value) { "请先完成强制更新" }
                            val handler = checkNotNull(remoteAnswerHandler) { "司机端接听服务未就绪" }
                            handler(command.answer)
                        }
                        reportCommand(id, outcome.getOrElse {
                            if (it is IllegalStateException) it.message ?: "接听被拒绝" else "接听执行异常"
                        }, outcome.isSuccess, true)
                        return@collect
                    }
                    if (!queue.trySend(Triple(id, message.connectionId, command)).isSuccess)
                        reportCommand(id, "执行失败：指令队列已满", false, true)
                } catch (error: Exception) {
                    val reason = when {
                        error is IllegalArgumentException -> error.message ?: "报文格式无效"
                        error is IllegalStateException && error.message == "语音请求已取消或超时" -> "语音请求已取消或超时"
                        else -> "报文格式无效"
                    }
                    if (receipt.optString("cmdType") == "operate_camera") {
                        com.fuji.xiaoji.camera.HikLog.w("[真实 WS/$id] 拒绝：$reason")
                    }
                    DownlinkDiagnostics.playback(id, "指令拒绝：$reason", false)
                    Timber.tag("WsCommand").w("event=rejected id=%d reason=%s", id, reason)
                    if (dialing) Timber.tag("DialDiag").w("source=ws id=%d event=rejected reason=%s", id, reason)
                }
            }
        }
        h5TokenJob = scope.launch {
            state.map { it.status to it.connectionId }.distinctUntilChanged().collect { (status, id) ->
                if (status != WebSocketStatus.CONNECTED || h5TokenConnectionId != id) clearH5Token()
            }
        }
        heartbeatJob = scope.launch {
            state.map { it.status to it.connectionId }.distinctUntilChanged().collectLatest { (status, id) ->
                if (status == WebSocketStatus.CONNECTED) {
                    try {
                        BusinessHeartbeat(equipCode, BuildConfig.VERSION_NAME).run { packet ->
                            val accepted = send(packet, id) == com.fuji.foundation.websocket.WebSocketSendResult.ACCEPTED
                            Timber.tag("WsHeartbeat").i(
                                "业务心跳：连接=%d client_type=%s 已发送=%s",
                                id, BuildConfig.CLIENT_TYPE.ifBlank { "未传" }, accepted,
                            )
                            if (!accepted && state.value.connectionId == id) manager.reconnect()
                            accepted
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        Timber.tag("WsHeartbeat").w("业务心跳配置错误：%s", error.javaClass.simpleName)
                        mutableDeviceTokenStatus.value = "业务报文配置错误，请检查加密设置"
                        manager.stop()
                    }
                }
            }
        }
        authJob = scope.launch {
            state.map { Triple(it.status, it.problem, it.connectionId) }.distinctUntilChanged()
                .collectLatest { (status, problem, _) ->
                    if (status == WebSocketStatus.BLOCKED && problem != WebSocketProblem.CONFIGURATION &&
                        connectionExpected.value) {
                        val wait = authRefresh.nextDelay()
                        if (problem == WebSocketProblem.AUTHENTICATION) {
                            mutableDeviceTokenStatus.value = "WebSocket 鉴权失败，${wait / 1000} 秒后重新获取设备令牌"
                        }
                        delay(wait)
                        if (running && connectionExpected.value) {
                            when (problem) {
                                WebSocketProblem.AUTHENTICATION, WebSocketProblem.NETWORK_MONITOR ->
                                    applyConfiguration(context.applicationContext)
                                else -> manager.reconnect()
                            }
                        }
                    } else if (status == WebSocketStatus.CONNECTED) {
                        delay(60_000)
                        authRefresh.stable()
                    }
                }
        }
        applyConfiguration(context)
    }

    /** 主线程访问；同一个连接上的 H5 指令共用第一次获取的参数。 */
    private fun ensureH5Token(connectionId: Long): Deferred<Result<Map<String, String>>> {
        check(running && state.value.status == WebSocketStatus.CONNECTED &&
            state.value.connectionId == connectionId) { "指令连接已失效" }
        if (h5TokenConnectionId == connectionId) h5TokenRequest?.let { return it }
        clearH5Token()
        h5TokenConnectionId = connectionId
        return scope.async(Dispatchers.IO) {
            try {
                val parameters = deviceTokenClient.fetch(ServerEndpointSettings.httpUrl(appContext), deviceCode, BuildConfig.VERSION_NAME)
                Timber.tag("H5Token").i("H5 参数获取成功：连接=%d 字段数=%d", connectionId, parameters.size)
                Result.success(parameters)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.tag("H5Token").w("H5 参数获取失败：连接=%d 类型=%s", connectionId, error.javaClass.simpleName)
                Result.failure(error)
            }
        }.also { h5TokenRequest = it }
    }

    private fun clearH5Token() {
        h5TokenRequest?.cancel()
        h5TokenRequest = null
        h5TokenConnectionId = null
    }

    private fun commandConnectionValid(id: Long, connectionId: Long): Boolean {
        val pending = pendingCommands[id] ?: return false
        return running && (pending.simulated ||
            (state.value.status == WebSocketStatus.CONNECTED && state.value.connectionId == connectionId))
    }

    private fun onTtsListenRequested(id: Long) {
        Timber.tag("WsTts").i("TTS 播报完成且 listen=true，准备唤起讯飞听写：id=%d", id)
        val intercepted = runCatching { ttsListenInterceptor?.invoke() == true }
            .onFailure { Timber.tag("WsTts").w(it, "TTS listen 拦截器执行异常：id=%d", id) }
            .getOrDefault(false)
        if (intercepted) {
            Timber.tag("WsTts").i("TTS listen 已由当前来电流程接管：id=%d", id)
            return
        }
        VoiceController.wakeFromTtsListen(
            onStarted = { Timber.tag("WsTts").i("TTS listen 已唤起讯飞听写：id=%d", id) },
            onRejected = { reason -> Timber.tag("WsTts").w("TTS listen 未唤起讯飞听写：id=%d reason=%s", id, reason) },
        )
    }

    private fun enqueueSpeech(id: Long, text: String, connectionId: Long, requestId: String?): Boolean =
        ttsPlayer?.enqueue(id, text) {
            commandConnectionValid(id, connectionId) &&
                VoiceRequestTracker.shared.canExecute(requestId) && !com.fuji.foundation.update.RequiredUpdate.required.value
        } == true

    private fun reportCommand(id: Long, outcome: String, executed: Boolean, terminal: Boolean) {
        val pending = if (terminal) pendingCommands.remove(id) else pendingCommands[id]
        if (pending?.simulated == true) {
            mutableOpenAppTestState.value = OpenAppTestState(outcome, running = !terminal)
        }
        DownlinkDiagnostics.playback(id, outcome, executed)
        Timber.tag("WsCommand").i("指令结果：id=%d type=%s executed=%s outcome=%s", id, pending?.command?.type, executed, outcome)
        if (pending?.command?.type == "operate_camera") {
            com.fuji.xiaoji.camera.HikLog.i("[真实 WS/$id] ${pending.command.operation}/${pending.command.value} $outcome")
        }
        val stage = when (outcome) {
            "指令已接受" -> "accepted"
            "执行失败：指令队列已满" -> "queue_full"
            "执行失败：设备响应超时" -> "timed_out"
            "执行已取消", "服务停止，执行已取消", "播放已取消" -> "cancelled"
            else -> if (terminal) "finished" else "executing"
        }
        Timber.tag("WsCommand").i("event=%s id=%d terminal=%s executed=%s",
            stage, id, terminal, executed)
        if (terminal && pending?.command?.type == "call_up") {
            Timber.tag("DialDiag").i("source=ws id=%d event=finished submitted=%s", id, executed)
        }
        if (terminal && pending != null && !pending.simulated) {
            VoiceRequestTracker.shared.finished(pending.command.requestId, outcome, executed)
        }
        if (terminal && pending != null && !pending.simulated && BuildConfig.WS_COMMAND_ACK) {
            val data = org.json.JSONObject().put("type", "app").put("cmdType", "command_result")
                .put("equipCode", deviceCode).put("version", BuildConfig.VERSION_NAME)
                .put("messageId", pending.command.id).put("requestId", pending.command.requestId)
                .put("executed", executed).put("outcome", outcome).put("timestamp", System.currentTimeMillis())
            val packet = org.json.JSONObject().put("code", 0).put("msg", "success").put("data", data)
            runCatching { send(packet.toString(), pending.connectionId) }.onSuccess {
                Timber.tag("WsCommand").i("event=ack id=%d sendResult=%s", id, it)
            }.onFailure {
                Timber.tag("WsCommand").w("指令回执未发送：%s", it.javaClass.simpleName)
                Timber.tag("WsCommand").w("event=ack_failed id=%d error=%s", id, it.javaClass.simpleName)
            }
        }
    }

    private fun applyConfiguration(context: Context) {
        val config = configuration(context)
        val expected = config.enabled && config.url.isNotBlank() && config.validationError() == null
        connectionExpected.value = expected
        mutableDeviceTokenStatus.value = "未开始"
        deviceTokenJob?.cancel()
        clearH5Token()
        manager.stop()
        val encrypted = encryptionEnabled(context)
        codec = ServerPacketCodec.webSocket(encrypted = encrypted)
        activePacketMode = if (encrypted) "SM4/ECB/PKCS7" else "JSON"
        if (expected) {
            val httpUrl = ServerEndpointSettings.httpUrl(context)
            deviceTokenJob = scope.launch {
                val equipCode = deviceCode
                if (equipCode.isBlank()) {
                    mutableDeviceTokenStatus.value = "无法获取设备标识"
                    Timber.w("无法获取设备标识，暂停连接")
                    return@launch
                }
                retryDeviceToken(onFailure = { error, attempt, waitMillis ->
                    val reason = if (error is DeviceTokenHttpException) "HTTP ${error.statusCode}"
                        else error.javaClass.simpleName
                    mutableDeviceTokenStatus.value = "获取设备令牌第 $attempt 次失败，${waitMillis / 1000} 秒后重试（$reason）"
                    Timber.tag("WsDiag").w("event=token_retry attempt=%d waitMs=%d reason=%s", attempt, waitMillis, reason)
                }) { attempt ->
                    val url = deviceTokenRequest.withLock {
                        mutableDeviceTokenStatus.value = "正在获取设备令牌（第 $attempt 次）"
                        runInterruptible(Dispatchers.IO) {
                            deviceTokenClient.fetchWebSocketUrl(config.url, httpUrl, equipCode, BuildConfig.VERSION_NAME)
                        }
                    }
                    mutableDeviceTokenStatus.value = "已获取设备令牌"
                    manager.start(WebSocketConfig(url, config.enabled, config.allowInsecure, config.headers))
                    Timber.i("已获取设备令牌，正在建立服务器连接")
                }
            }
        } else {
            manager.start(config)
        }
        if (expected) {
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
        outageJob?.cancel()
        outageJob = null
        connectionExpected.value = false
        mutableProlongedOutage.value = false
        ttsPlayer?.stop()
        ttsPlayer = null
        mutableDeviceTokenStatus.value = "已停止"
        commandQueue?.cancel()
        commandQueue = null
        commandJob?.cancel()
        commandJob = null
        pendingCommands.keys.toList().forEach { reportCommand(it, "服务停止，执行已取消", false, true) }
        h5TokenJob?.cancel()
        h5TokenJob = null
        clearH5Token()
        authJob?.cancel()
        authJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        receiveJob?.cancel()
        receiveJob = null
        deviceTokenJob?.cancel()
        deviceTokenJob = null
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
            WebSocketStatus.STOPPED -> if (running) mutableDeviceTokenStatus.value else "服务未启动"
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

private fun defaultSocketUrl(): String =
    if (BuildConfig.FLAVOR == "driver") BuildConfig.DRIVER_WS_URL else BuildConfig.WS_URL

/** 司机端升级时迁移旧版保存的车机默认地址，保留手动设置的联调地址。 */
internal fun resolveSocketUrl(savedUrl: String?): String {
    if (savedUrl == null) return defaultSocketUrl()
    if (BuildConfig.FLAVOR == "driver" &&
        savedUrl.trimEnd('/', '?') == BuildConfig.WS_URL.trimEnd('/', '?')
    ) return defaultSocketUrl()
    return savedUrl
}
