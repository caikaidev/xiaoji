package com.fuji.xiaoji.web.bridge

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.WebView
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
    private var voiceReady = false
    private var openingSettings = false
    private val session = BridgeSession(::send, SystemClock::elapsedRealtime, ::snapshot)
    val transport = HomeBridge(
        receive = { message -> main.post { if (trusted()) session.receive(message) } },
        legacyOpenSettings = { main.post { if (trusted()) runCatching { openSettings() } } },
    )
    private val ticker = object : Runnable {
        override fun run() {
            if (destroyed) return
            session.tick()
            deliverVoice()
            main.postDelayed(this, 500)
        }
    }

    init {
        session.register("bridge.ping") { _, reply -> reply(BridgeReply(JSONObject().put("pong", true))) }
        // 用真实的 Native -> H5 request/response 验证双向 RPC，不伪装成单向事件。
        session.register("bridge.pingH5") { _, reply -> session.request("bridge.ping", JSONObject(), callback = reply) }
        session.register("voice.ready") { _, reply ->
            voiceReady = true
            reply(BridgeReply(accepted()))
        }
        session.register("voice.cancel") { _, reply ->
            HomeVoiceRuntime.cancel()
            reply(BridgeReply(accepted()))
        }
        session.register("app.getState") { _, reply -> reply(BridgeReply(appState())) }
        session.register("settings.open") { _, reply -> openSettings(); reply(BridgeReply(accepted())) }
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
        main.post(ticker)
    }

    fun pageStarted() {
        voiceReady = false
        HomeVoiceRuntime.pageLost()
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
        HomeVoiceRuntime.pageLost()
        session.reset()
        main.removeCallbacksAndMessages(null)
    }

    private fun deliverVoice() {
        if (!voiceReady || !session.ready || !resumed || !trusted()) return
        if (activity.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) return
        HomeVoiceRuntime.delivery.cancelOtherRound(VoiceController.panel.value?.session)
        val command = HomeVoiceRuntime.delivery.take() ?: return
        val params = JSONObject().put("commandId", command.id).put("text", command.text)
            .put("remainingMs", (command.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        session.request("voice.handle", params) { reply ->
            if (!resumed || !trusted()) HomeVoiceRuntime.complete(command.id, null, "NOT_FOREGROUND")
            else HomeVoiceRuntime.complete(command.id, reply.result, reply.error?.code)
        }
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
        session.event("app.state", appState())
        session.event("voice.state", voiceState())
        session.event("camera.stateChanged", cameraState())
        VoiceRecognitionEvents.latest?.let { session.event("voice.recognized", recognition(it, true)) }
    }
    private fun appState() = JSONObject().put("homeVisible", resumed).put("voiceOwner", if (ServerWebSocket.configuration(activity).url.isNotBlank()) "native" else if (HomeVoiceRuntime.enabled) "h5" else "native")
        .put("camera", cameraState()).put("backgroundVehicleChannel", "not_configured")
        .put("voiceBackend", if (ServerWebSocket.configuration(activity).url.isNotBlank()) "websocket" else "gemini")
    private fun cameraState(state: CameraPreviewSession.State = CameraPreviewController.state.value) = JSONObject()
        .put("phase", state.phase).put("mode", state.mode.name.lowercase(Locale.ROOT)).put("visible", state.visible)
        .put("frameReady", state.frameReady).put("error", state.error ?: JSONObject.NULL)
    private fun recognition(value: VoiceRecognitionEvents.Recognition, replayed: Boolean) = JSONObject()
        .put("eventId", value.id).put("text", value.text).put("atMillis", value.atMillis)
        .put("handledBy", "native").put("replayed", replayed).put("actionable", false)
    private fun accepted() = JSONObject().put("accepted", true)
}

