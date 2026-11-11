package com.fuji.xiaoji.web.bridge

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.WebView
import com.fuji.xiaoji.websocket.DownlinkDiagnostics
import com.fuji.xiaoji.websocket.ServerSttClient
import com.fuji.xiaoji.BuildConfig
import android.provider.Settings
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import com.fuji.xiaoji.MainActivity
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.fuji.xiaoji.SettingsActivity
import com.fuji.xiaoji.camera.CameraMode
import com.fuji.xiaoji.camera.CameraPreviewController
import com.fuji.xiaoji.camera.CameraPreviewSession
import com.fuji.xiaoji.voice.HomeVoiceRuntime
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.voice.VoiceRecognitionEvents
import com.fuji.xiaoji.web.HomeBridge
import com.fuji.xiaoji.web.HomePagePolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

/** WebView 适配层：固定接收函数、主线程调度、页面信任校验和能力白名单。 */
class HomeBridgeHost(private val activity: MainActivity, private val web: WebView) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private var destroyed = false
    private var resumed = false
    private var openingSettings = false
    private var httpTesting = false
    private val sttClient = ServerSttClient()
    private val session = BridgeSession(::send, SystemClock::elapsedRealtime, ::snapshot)
    val transport = HomeBridge(
        receive = { message -> main.post { if (trusted()) session.receive(message) } },
        legacyOpenSettings = { main.post { if (trusted()) runCatching { openSettings() } } },
    )
    private val ticker = object : Runnable {
        override fun run() {
            if (destroyed) return
            session.tick()
            main.postDelayed(this, 500)
        }
    }

    init {
        session.register("bridge.ping") { _, reply -> reply(BridgeReply(JSONObject().put("pong", true))) }
        // 用真实的 Native -> H5 request/response 验证双向 RPC，不伪装成单向事件。
        session.register("bridge.pingH5") { _, reply -> session.request("bridge.ping", JSONObject(), callback = reply) }
        session.register("voice.ready") { _, reply ->
            // 兼容旧页面握手；不再向 H5 交付语音决策。
            reply(BridgeReply(accepted()))
        }
        session.register("voice.cancel") { _, reply ->
            HomeVoiceRuntime.cancel()
            reply(BridgeReply(accepted()))
        }
        session.register("app.getState") { _, reply -> reply(BridgeReply(appState())) }
        session.register("settings.open") { _, reply -> openSettings(); reply(BridgeReply(accepted())) }
        session.register("debug.getState") { _, reply -> reply(BridgeReply(debugState())) }
        session.register("debug.simulate") { params, reply ->
            requireVisibleDebugHost()
            val text = params.opt("text") as? String
                ?: throw BridgeFailure("INVALID_PARAMS", "请输入 JSON 消息")
            if (text.length > 16_000) throw BridgeFailure("INVALID_PARAMS", "模拟消息不得超过 16000 字符")
            reply(BridgeReply(DownlinkDiagnostics.receive(text, true, ServerWebSocket.state.value.connectionId)))
        }
        session.register("debug.stt") { params, reply ->
            requireVisibleDebugHost()
            if (httpTesting) throw BridgeFailure("BUSY", "HTTP 测试正在进行")
            val text = (params.opt("text") as? String).orEmpty().trim()
            if (text.isEmpty() || text.length > 4_000) throw BridgeFailure("INVALID_PARAMS", "识别文本需为 1 至 4000 字符")
            httpTesting = true
            scope.launch {
                val started = SystemClock.elapsedRealtime()
                try {
                    val result = withContext(Dispatchers.IO) {
                        sttClient.test(BuildConfig.HTTP_URL, deviceCode(), BuildConfig.VERSION_NAME, text)
                    }
                    reply(BridgeReply(JSONObject().put("successful", result.successful)
                        .put("httpCode", result.httpCode).put("code", result.businessCode ?: JSONObject.NULL)
                        .put("elapsedMillis", result.elapsedMillis)
                        .put("message", if (result.successful) "上报成功；请观察真实 WS 指令执行记录" else "上报失败，请检查 HTTP 状态和业务 code")))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reply(BridgeReply(JSONObject().put("successful", false)
                        .put("elapsedMillis", SystemClock.elapsedRealtime() - started)
                        .put("error", error.javaClass.simpleName).put("message", "HTTP 请求未完成，不自动重试")))
                } finally { httpTesting = false }
            }
        }
        session.register("camera.getState") { _, reply -> reply(BridgeReply(cameraState())) }
        session.register("camera.open") { params, reply ->
            requireVisibleCameraHost()
            val mode = (params.opt("mode") as? String)?.let { value -> CameraMode.entries.firstOrNull { it.name.lowercase(Locale.ROOT) == value } }
                ?: throw BridgeFailure("INVALID_PARAMS", "mode 必须是 overview/ch1/ch2/ch3/ch4")
            if (CameraPreviewController.state.value.phase == "closing") throw BridgeFailure("BUSY", "摄像头正在关闭")
            CameraPreviewController.open(activity, mode)
            reply(BridgeReply(accepted().put("state", cameraState())))
        }
        session.register("camera.close") { _, reply ->
            requireVisibleCameraHost()
            CameraPreviewController.close()
            reply(BridgeReply(accepted().put("state", cameraState())))
        }
        scope.launch {
            CameraPreviewController.state.collect { session.event("camera.stateChanged", cameraState(it)) }
        }
        scope.launch {
            VoiceRecognitionEvents.events.collect { session.event("voice.recognized", recognition(it, false)) }
        }
        scope.launch {
            VoiceController.panel.collect { session.event("voice.state", voiceState()) }
        }
        scope.launch { ServerWebSocket.state.collect { session.event("debug.state", debugState()) } }
        scope.launch { ServerWebSocket.loginPhase.collect { session.event("debug.state", debugState()) } }
        scope.launch {
            DownlinkDiagnostics.latest.collect { value -> value?.let { session.event("debug.downlink", it) } }
        }
        main.post(ticker)
    }

    fun pageStarted() {
        session.reset()
    }
    fun visibility(value: Boolean) {
        resumed = value
        HomeVoiceRuntime.homeVisible = value
        if (value) openingSettings = false
        session.event("app.visibilityChanged", JSONObject().put("homeVisible", value))
    }
    fun destroy() {
        destroyed = true
        scope.cancel()
        HomeVoiceRuntime.homeVisible = false
        session.reset()
        main.removeCallbacksAndMessages(null)
    }

    private fun voiceState() = JSONObject().apply {
        val state = VoiceController.panel.value
        put("active", state != null)
        if (state != null) {
            put("round", state.session).put("phase", state.phase.name)
            put("text", state.text).put("pending", state.pending)
            put("answer", state.answer ?: JSONObject.NULL).put("error", state.error ?: JSONObject.NULL)
        }
    }

    private fun openSettings() {
        if (!resumed) throw BridgeFailure("NOT_FOREGROUND", "首页不可见")
        if (openingSettings) throw BridgeFailure("BUSY", "正在打开设置")
        openingSettings = true
        try { activity.startActivity(Intent(activity, SettingsActivity::class.java)) }
        catch (e: Exception) { openingSettings = false; throw e }
    }

    private fun requireVisibleCameraHost() {
        if (com.fuji.foundation.update.RequiredUpdate.required.value)
            throw BridgeFailure("UPDATE_REQUIRED", "请先完成强制更新")
        // 相机覆盖首页后仍允许 H5 切换/关闭；切到其他 App 或锁屏不能从此接口强行拉起。
        if (!resumed && !CameraPreviewController.state.value.visible) {
            throw BridgeFailure("NOT_FOREGROUND", "H5 设备操作要求首页或预览可见；后台车况由原生通道处理")
        }
        val keyguard = activity.getSystemService(android.app.KeyguardManager::class.java)
        if (keyguard.isKeyguardLocked) throw BridgeFailure("NOT_FOREGROUND", "锁屏车况由原生通道处理")
    }

    private fun trusted() = !destroyed && !activity.isFinishing && !activity.isDestroyed && HomePagePolicy.isLocalPage(web.url)
    private fun send(message: JSONObject) {
        if (!trusted()) return
        // 数据只作为 JSON 字符串传递，不能拼接为可执行代码/回调函数名。
        val payload = JSONObject.quote(message.toString()).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        web.evaluateJavascript("window.XiaojiBridge && window.XiaojiBridge._receive(JSON.parse($payload));", null)
    }
    private fun snapshot() {
        session.event("debug.state", debugState())
        DownlinkDiagnostics.latest.value?.let { session.event("debug.downlink", it) }
        session.event("app.state", appState())
        session.event("voice.state", voiceState())
        session.event("camera.stateChanged", cameraState())
        VoiceRecognitionEvents.latest?.let { session.event("voice.recognized", recognition(it, true)) }
    }
    private fun appState() = JSONObject().put("homeVisible", resumed).put("voiceOwner", "native")
        .put("camera", cameraState()).put("backgroundVehicleChannel", "not_configured")
        .put("voiceBackend", "http")
        .put("voiceConfigured", ServerWebSocket.configuration(activity).url.isNotBlank())
    private fun requireVisibleDebugHost() {
        if (!resumed || activity.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) {
            throw BridgeFailure("NOT_FOREGROUND", "请在解锁且首页可见时测试")
        }
    }
    private fun deviceCode() = Settings.Secure.getString(activity.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
    private fun debugState(): JSONObject {
        val state = ServerWebSocket.state.value
        val config = ServerWebSocket.configuration(activity)
        // 配置地址可能包含手工填写的鉴权参数，页面仅展示主机与路径。
        val wsAddress = runCatching {
            val uri = java.net.URI(config.url)
            java.net.URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null).toString()
        }.getOrDefault("地址无效")
        return JSONObject().put("status", state.status.name).put("description", ServerWebSocket.statusText(state))
            .put("login", ServerWebSocket.loginPhase.value).put("url", wsAddress)
            .put("equipCode", deviceCode()).put("version", BuildConfig.VERSION_NAME)
            .put("httpUrl", BuildConfig.HTTP_URL.trimEnd('/') + "/app-api/app/stt")
            .put("enabled", config.enabled).put("problem", state.problem.name)
            .put("connectionId", state.connectionId).put("retryAttempt", state.retryAttempt)
            .put("retryDelayMillis", state.retryDelayMillis).put("httpCode", state.httpCode ?: JSONObject.NULL)
            .put("lastMessageAtMillis", state.lastMessageAtMillis ?: JSONObject.NULL)
            .put("receivedMessages", state.receivedMessages)
            .put("packetMode", "HTTP JSON / WS ${ServerWebSocket.packetModeLabel(activity)}")
            .put("requestCorrelation", BuildConfig.WS_REQUEST_CORRELATION)
            .put("commandAck", BuildConfig.WS_COMMAND_ACK)
            .put("commandHistory", org.json.JSONArray(DownlinkDiagnostics.history.value))
            .put("requestHistory", org.json.JSONArray(com.fuji.xiaoji.websocket.VoiceRequestTracker.shared.records.value.map {
                JSONObject().put("requestId", it.id).put("stage", it.stage).put("outcome", it.outcome).put("atMillis", it.atMillis)
            }))
    }
    private fun cameraState(state: CameraPreviewSession.State = CameraPreviewController.state.value) = JSONObject()
        .put("phase", state.phase).put("mode", state.mode.name.lowercase(Locale.ROOT)).put("visible", state.visible)
        .put("frameReady", state.frameReady).put("error", state.error ?: JSONObject.NULL)
    private fun recognition(value: VoiceRecognitionEvents.Recognition, replayed: Boolean) = JSONObject()
        .put("eventId", value.id).put("text", value.text).put("atMillis", value.atMillis)
        .put("handledBy", "native").put("replayed", replayed).put("actionable", false)
    private fun accepted() = JSONObject().put("accepted", true)
}

