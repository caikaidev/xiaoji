package com.fuji.xiaoji.voice

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.MainActivity
import com.fuji.xiaoji.assistant.Assistant
import com.fuji.xiaoji.camera.CameraMode
import com.fuji.xiaoji.camera.CameraPreviewController
import com.fuji.xiaoji.web.HomePagePolicy
import org.json.JSONObject
import timber.log.Timber

/** 应用级暂存，不持有 Activity；进程退出即丢弃旧指令，不在下次启动时补执行。 */
object HomeVoiceRuntime : VoiceQueryHandler {
    val enabled = HomePagePolicy(BuildConfig.HOME_URL, BuildConfig.HOME_ALLOWED_HOSTS).bridgeEnabled
    private val main = Handler(Looper.getMainLooper())
    val delivery = VoiceCommandDelivery(SystemClock::elapsedRealtime)
    private var respond: ((VoiceAnswer) -> Unit)? = null
    private lateinit var app: Context
    private var wakeRound: Int? = null
    private var pageGeneration = 0
    private var cancelAccepted: (() -> Unit)? = null

    fun init(context: Context) {
        app = context.applicationContext
    }

    fun homeIntent(context: Context) = Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    /** 只请求拉起，不把 startActivity 返回当作成功；成功以首页可见和 H5 就绪为准。 */
    fun wake(round: Int) {
        cancelAccepted?.invoke()
        cancelAccepted = null
        wakeRound = round
        delivery.cancelOtherRound(round)
        runCatching { app.startActivity(homeIntent(app)) }
            .onSuccess { Timber.i("语音请求恢复 H5 首页，等待页面可见") }
            .onFailure { Timber.w(it, "语音恢复首页失败，请点击语音通知") }
    }

    override fun onQuery(text: String, respond: (VoiceAnswer) -> Unit) {
        val round = VoiceController.panel.value?.session ?: return
        main.post {
            if (VoiceController.panel.value?.session != round) return@post
            val command = delivery.offer(text, round) { code ->
                this.respond = null
                Timber.w("语音 H5 交付结束：%s", code)
                respond(VoiceAnswer(when (code) {
                    "TIMEOUT" -> "首页未及时就绪或回复，请打开小集后重试"
                    "PAGE_UNLOADED" -> "页面已重载，本轮操作已取消，请重新说一次"
                    else -> "本轮语音处理已取消或失败：$code"
                }))
            }
            this.respond = respond
            // 单次截止检查，即使没有 Activity 也能结束；空闲时不轮询应用进程。
            main.postDelayed({
                if (delivery.current?.id == command.id) delivery.tick()
            }, 15_000)
        }
    }

    /** H5 只返回声明式决策，Native 校验后执行；超时不回退 Assistant，避免双执行。 */
    fun complete(id: String, result: JSONObject?, error: String?) {
        delivery.cancelOtherRound(VoiceController.panel.value?.session)
        val command = delivery.current ?: return
        if (command.id != id) return
        if (error != null) { delivery.fail(error); return }
        if (result?.optString("commandId") != id) { delivery.fail("INVALID_ACK"); return }
        val callback = respond ?: return
        val generation = pageGeneration
        val reply: (VoiceAnswer) -> Unit = { answer ->
            main.post {
                if (VoiceController.panel.value?.session == command.round && generation == pageGeneration) {
                    cancelAccepted = null
                    if (!homeVisible || locked()) callback(VoiceAnswer("首页已离开或设备已锁屏，本轮操作取消"))
                    else callback(VoiceAnswer(answer.text, answer.action?.let { action -> Runnable {
                        if (homeVisible && !locked() && wakeRound == command.round && generation == pageGeneration) action.run()
                    } }, answer.actionDelayMs))
                }
            }
        }
        if (!delivery.accept(id)) return
        respond = null
        cancelAccepted = { callback(VoiceAnswer("页面或语音轮次已变化，本轮操作取消")) }
        when (result.optString("action")) {
            "native.assistant" -> Assistant.onQuery(command.text, reply)
            "reply" -> reply(VoiceAnswer(result.optString("text").take(1000)))
            "camera.open", "camera.close" -> {
                val mode = CameraMode.entries.firstOrNull { it.name.equals(result.optString("mode"), true) }
                if (result.optString("action") == "camera.open" && mode == null) {
                    reply(VoiceAnswer("摄像头通道无效")); return
                }
                reply(VoiceAnswer("正在处理摄像头指令", Runnable {
                    // 执行时再次验证前台状态；不能用过期 H5 决策从后台弹出画面。
                    if (!homeVisible || app.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) return@Runnable
                    if (result.optString("action") == "camera.close") CameraPreviewController.close()
                    else CameraPreviewController.open(app, mode!!)
                }))
            }
            else -> reply(VoiceAnswer("H5 返回了不支持的语音操作"))
        }
    }

    fun pageLost() {
        cancelAccepted?.invoke()
        cancelAccepted = null
        pageGeneration++
        delivery.pageLost()
    }

    fun cancel() {
        cancelAccepted = null
        pageGeneration++
        delivery.fail("CANCELLED")
        VoiceController.cancelPanel()
    }

    private fun locked() = app.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked

    var homeVisible: Boolean = false
}
