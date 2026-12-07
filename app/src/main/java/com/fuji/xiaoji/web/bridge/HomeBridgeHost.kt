package com.fuji.xiaoji.web.bridge

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.WebView
import com.fuji.xiaoji.websocket.DownlinkDiagnostics
import com.fuji.xiaoji.BuildConfig
import android.provider.Settings
import com.fuji.xiaoji.MainActivity
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.fuji.xiaoji.SettingsActivity
import com.fuji.xiaoji.camera.CameraPositionMapping
import com.fuji.xiaoji.camera.CameraMode
import com.fuji.xiaoji.camera.HikLog
import com.fuji.xiaoji.camera.HikPreviewApp
import com.fuji.xiaoji.camera.PreviewLaunchOrigin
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

/** WebView 适配层：固定接收函数、主线程调度、页面信任校验和能力白名单。 */
class HomeBridgeHost(private val activity: MainActivity, private val web: WebView) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private var destroyed = false
    private var resumed = false
    private var openingSettings = false
    private val session = BridgeSession(::send, SystemClock::elapsedRealtime, ::snapshot)
    val transport = HomeBridge(
        receive = { message -> main.post {
            val allowed = trusted()
            val envelope = runCatching { JSONObject(message) }.getOrNull()
            // 仅记录协议字段，不记录业务参数、令牌和状态数据。
            timber.log.Timber.i("H5 bridge receive: type=%s id=%s method=%s trusted=%s ready=%s sessionMatch=%s",
                envelope?.optString("type")?.take(20), envelope?.optString("id")?.take(40),
                envelope?.optString("method")?.take(80), allowed, session.ready,
                envelope?.optString("sessionId") == session.sessionId)
            if (allowed) session.receive(message)
        } },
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
        session.register("camera.getState") { _, reply -> reply(BridgeReply(cameraState())) }
        session.registerWithId("camera.open") { id, params, reply ->
            requireVisibleCameraHost(id)
            val mode = params.opt("mode") as? String
            if (mode == null || (mode !in CameraPositionMapping.positions && CameraMode.fromWire(mode) == null))
                rejectCameraOpen(id, "INVALID_PARAMS", "无法解析摄像头模式")
            val result = HikPreviewApp.open(activity, PreviewLaunchOrigin.MESSAGE, "H5/$id/open/$mode")
            reply(BridgeReply(accepted().put("state", cameraState()).apply {
                when (result) {
                    HikPreviewApp.Result.IGNORED -> put("ignored", true).put("reason", "foreground_page_match")
                    HikPreviewApp.Result.ALREADY_FOREGROUND -> put("reason", "already_foreground")
                    HikPreviewApp.Result.REQUESTED -> put("reason", "launch_requested")
                }
            }))
        }
        session.registerWithId("camera.close") { id, _, reply ->
            HikLog.i("source=H5/$id operation=close reason=external_preview")
            reply(BridgeReply(accepted().put("state", cameraState()).put("ignored", true).put("reason", "external_preview")))
        }
        scope.launch {
            VoiceRecognitionEvents.events.collect { session.event("voice.recognized", recognition(it, false)) }
        }
        scope.launch {
            VoiceController.panel.collect { session.event("voice.state", voiceState()) }
        }
        scope.launch { ServerWebSocket.state.collect { session.event("debug.state", debugState()) } }
        scope.launch { ServerWebSocket.deviceTokenStatus.collect { session.event("debug.state", debugState()) } }
        scope.launch {
            DownlinkDiagnostics.latest.collect { value -> value?.let { session.event("debug.downlink", it) } }
        }
        main.post(ticker)
    }

    fun pageStarted() {
        timber.log.Timber.i("H5 bridge pageStarted: reset session")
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

    private fun rejectCameraOpen(id: String, code: String, reason: String): Nothing {
        HikLog.i("source=H5/$id operation=open errorCode=$code reason=$reason")
        throw BridgeFailure(code, reason)
    }

    private fun requireVisibleCameraHost(id: String) {
        if (com.fuji.foundation.update.RequiredUpdate.required.value)
            rejectCameraOpen(id, "UPDATE_REQUIRED", "请先完成强制更新")
        if (!resumed) {
            rejectCameraOpen(id, "NOT_FOREGROUND", "H5 设备操作要求首页可见；后台车况由原生通道处理")
        }
        val keyguard = activity.getSystemService(android.app.KeyguardManager::class.java)
        if (keyguard.isKeyguardLocked) rejectCameraOpen(id, "NOT_FOREGROUND", "锁屏车况由原生通道处理")
    }

    private fun trusted() = !destroyed && !activity.isFinishing && !activity.isDestroyed && HomePagePolicy.isLocalPage(web.url)
    private fun send(message: JSONObject) {
        if (!trusted()) return
        // 数据只作为 JSON 字符串传递，不能拼接为可执行代码/回调函数名。
        val payload = JSONObject.quote(message.toString()).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        val type = message.optString("type")
        val id = message.optString("id")
        web.evaluateJavascript(
            "(function(){try{if(!window.XiaojiBridge)return 'bridge_missing';" +
                "window.XiaojiBridge._receive(JSON.parse($payload));return 'delivered';" +
                "}catch(e){return 'receive_error:'+String(e.name);}})();",
        ) { result ->
            if (type != "event" || result != "\"delivered\"") {
                timber.log.Timber.i("H5 bridge send: type=%s id=%s ok=%s result=%s",
                    type, id, message.opt("ok"), result)
            }
        }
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
            .put("deviceTokenStatus", ServerWebSocket.deviceTokenStatus.value).put("url", wsAddress)
            .put("equipCode", deviceCode()).put("version", BuildConfig.VERSION_NAME)
            .put("httpUrl", com.fuji.xiaoji.websocket.ServerEndpointSettings.httpUrl(activity) + "/app-api/app/stt")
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
    private fun cameraState() = JSONObject().put("phase", "external").put("package", HikPreviewApp.PACKAGE)
        .put("mode", JSONObject.NULL).put("visible", JSONObject.NULL).put("frameReady", JSONObject.NULL)
        .put("error", JSONObject.NULL)
    private fun recognition(value: VoiceRecognitionEvents.Recognition, replayed: Boolean) = JSONObject()
        .put("eventId", value.id).put("text", value.text).put("atMillis", value.atMillis)
        .put("handledBy", "native").put("replayed", replayed).put("actionable", false)
    private fun accepted() = JSONObject().put("accepted", true)
}
