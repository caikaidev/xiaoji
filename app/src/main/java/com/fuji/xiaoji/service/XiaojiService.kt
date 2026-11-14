package com.fuji.xiaoji.service

import android.Manifest
import android.app.Notification
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import com.fuji.foundation.service.KeepAlive
import androidx.core.content.ContextCompat
import com.fuji.foundation.service.KeepAliveNotification
import com.fuji.foundation.service.KeepAliveService
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.fuji.xiaoji.diagnostics.ServerLogUpload
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.R
import com.fuji.xiaoji.phone.CellularCallMonitor
import com.fuji.xiaoji.phone.CellularCallDiagnostics
import com.fuji.xiaoji.phone.CellularCallOverlay
import com.fuji.xiaoji.phone.CellularCallAudioProbe
import com.fuji.xiaoji.phone.CellularCallSettings
import com.fuji.xiaoji.phone.PhoneAnswerCommand
import com.fuji.xiaoji.voice.VoiceController
import timber.log.Timber
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 小集常驻前台服务，承载语音唤醒（[VoiceController]）。
 *
 * 前台服务类型：specialUse（常驻）+ microphone（后台录音）。Android 14+ 从后台（开机、保活拉起）
 * 启动时系统不允许带 microphone，此时退回仅 specialUse；开机恢复先尝试打开首页，再从前台恢复录音。
 */
class XiaojiService : KeepAliveService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var recoveryPrompt: VoiceRecoveryPrompt
    private lateinit var logUpload: ServerLogUpload
    private var backgroundRestore = false
    private var businessStarted = false
    private var microphoneAllowed = false
    private var updateJob: kotlinx.coroutines.Job? = null
    private var callMonitor: CellularCallMonitor? = null
    private lateinit var callOverlay: CellularCallOverlay
    private lateinit var callProbe: CellularCallAudioProbe
    private val mainHandler = Handler(Looper.getMainLooper())
    private var shownForCurrentCall = false
    private var autoAnswerAttempted = false
    private var phoneEventGeneration = 0
    @Volatile private var currentCallState: Int = TelephonyManager.CALL_STATE_IDLE

    override fun onCreate() {
        super.onCreate()
        recoveryPrompt = VoiceRecoveryPrompt(this)
        callOverlay = CellularCallOverlay(this)
        callProbe = CellularCallAudioProbe(this) { message ->
            CellularCallDiagnostics.probe = message
            callOverlay.updateProbe(message)
        }
        logUpload = ServerLogUpload(this, scope)
        scope.launch {
            com.fuji.foundation.update.RequiredUpdate.required.collect { required ->
                if (businessStarted) {
                    if (required) VoiceController.stop() else VoiceController.start(this@XiaojiService, microphoneAllowed)
                }
            }
        }
        scope.launch {
            VoiceController.state.map { it.status to it.audioReady }.distinctUntilChanged().collect {
                refreshNotification()
                updateRecoveryPrompt()
            }
        }
    }

    private fun updateRecoveryPrompt() {
        recoveryPrompt.update(VoiceController.state.value, backgroundRestore)
    }

    override fun buildNotification(): Notification =
        KeepAliveNotification.build(
            this,
            title = getString(R.string.app_name),
            text = when (VoiceController.state.value.status) {
                VoiceController.Status.NO_MIC_ACCESS -> "语音唤醒未启用，点击打开小集恢复"
                VoiceController.Status.NO_PERMISSION -> "缺少麦克风权限，点击打开小集授权"
                VoiceController.Status.NOT_CONFIGURED -> "语音配置缺失，点击打开小集检查"
                VoiceController.Status.ERROR -> "语音启动或运行异常，点击打开小集查看诊断"
                VoiceController.Status.WAITING_WAKE -> if (VoiceController.state.value.audioReady)
                    "语音已就绪，说${VoiceController.keywordLabel}即可唤醒" else "正在等待麦克风音频…"
                else -> "正在准备语音唤醒…"
            },
            smallIcon = R.drawable.ic_notification,
        )

    override fun foregroundServiceType(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        }
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        if (hasRecordAudio()) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        return type
    }

    override fun fallbackForegroundServiceType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        }

    override fun canStartBusiness(): Boolean = StartupPermissions.ready(this)

    override fun onKeepAliveStart(source: String?) {
        backgroundRestore = source != KeepAlive.SOURCE_MANUAL
        val micAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            (getForegroundServiceType() and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0
        Timber.d("XiaojiService running (source=%s, micAllowed=%s)", source, micAllowed)
        recoveryPrompt.onServiceStarted(source, micAllowed)
        ServerWebSocket.start(this)
        logUpload.start()
        if (updateJob?.isActive != true) updateJob = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(10 * 60 * 1000L)
                com.fuji.foundation.update.UpdateManager.check(this@XiaojiService)
            }
        }
        businessStarted = true
        microphoneAllowed = micAllowed
        if (!com.fuji.foundation.update.RequiredUpdate.required.value) VoiceController.start(this, micAllowed)
        // 监听手机本机的蜂窝来电；权限缺失时静默禁用，不影响其他业务。
        callMonitor?.stop()
        shownForCurrentCall = false
        autoAnswerAttempted = false
        phoneEventGeneration++
        callMonitor = CellularCallMonitor(this) { state ->
            mainHandler.post { onCellularCallState(state) }
        }.also { it.start() }
        updateRecoveryPrompt()
    }

    private fun onCellularCallState(state: Int) {
        if (!businessStarted) return
        val last = currentCallState
        currentCallState = state
        CellularCallDiagnostics.state(state)
        Timber.i("CellularCall event state=%s previous=%s", state, last)
        if (state == last) return  // 重复 RINGING 不能开启多轮监听。
        val eventId = ++phoneEventGeneration
        VoiceController.onCellularCallStateChanged(state) {
            // 只有 VoiceController 录音释放后才启动下一条录音链路。
            mainHandler.postDelayed({
                if (!businessStarted || currentCallState != TelephonyManager.CALL_STATE_RINGING ||
                    eventId != phoneEventGeneration || autoAnswerAttempted) return@postDelayed
                if (!CellularCallSettings.autoVoiceAnswer(this@XiaojiService)) {
                    CellularCallDiagnostics.probe = "诊断页已关闭自动语音接听"
                    callOverlay.updateProbe(CellularCallDiagnostics.probe)
                } else if (!microphoneAllowed) {
                    CellularCallDiagnostics.probe = "FGS 未持有麦克风类型，无法自动启动"
                    callOverlay.updateProbe(CellularCallDiagnostics.probe)
                } else startCellularAudioProbe(auto = true)
            }, 180L)
        }
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> if (!shownForCurrentCall) {
                shownForCurrentCall = true
                if (!callOverlay.showCall(::answerIncomingCellularCall, ::startCellularAudioProbe) {
                        callProbe.stop("已手动关闭测试弹框")
                    }) {
                    Timber.w("Call event received but no overlay; inspect vivo overlay permission")
                }
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                autoAnswerAttempted = true
                callProbe.stop("已接通，停止测试并释放麦克风")
                callOverlay.dismiss()
                shownForCurrentCall = true
                CellularCallDiagnostics.answer = "收到 OFFHOOK 回调"
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                autoAnswerAttempted = false
                callProbe.stop("来电结束，停止测试并释放麦克风")
                callOverlay.dismiss()
                shownForCurrentCall = false
            }
        }
    }

    override fun onKeepAliveStop() {
        phoneEventGeneration++
        callProbe.stop("语音服务已停止")
        callOverlay.dismiss()
        shownForCurrentCall = false
        callMonitor?.stop()
        callMonitor = null
        currentCallState = TelephonyManager.CALL_STATE_IDLE
        businessStarted = false
        updateJob?.cancel()
        updateJob = null
        recoveryPrompt.stop()
        logUpload.stop()
        ServerWebSocket.stop()
        VoiceController.stop()
    }

    override fun onDestroy() {
        phoneEventGeneration++
        callProbe.stop("语音服务已销毁")
        callOverlay.dismiss()
        shownForCurrentCall = false
        callMonitor?.stop()
        callMonitor = null
        currentCallState = TelephonyManager.CALL_STATE_IDLE
        businessStarted = false
        updateJob?.cancel()
        updateJob = null
        logUpload.stop()
        scope.cancel()
        recoveryPrompt.close()
        ServerWebSocket.stop()
        VoiceController.stop()
        super.onDestroy()
    }

    /** 本阶段只做独立手动测试，不会根据识别到的文字自动接听电话。 */
    private fun startCellularAudioProbe(auto: Boolean = false): String {
        if (!businessStarted || currentCallState != TelephonyManager.CALL_STATE_RINGING)
            return "当前没有正在响铃的本机来电，不能启动录音"
        if (!microphoneAllowed)
            return "小集常驻服务未获得 microphone 类型，请先打开小集恢复语音"
        val message = if (auto) callProbe.start(::onVoiceAnswerRecognized) else callProbe.start()
        CellularCallDiagnostics.probe = message
        callOverlay.updateProbe(message)
        Timber.i("Cellular voice recording started auto=%s: %s", auto, message)
        return message
    }

    /** 只有讯飞最终文本完整匹配本地白名单，且仍在当前响铃时才能执行一次自动接听。 */
    private fun onVoiceAnswerRecognized(text: String) {
        if (!businessStarted || currentCallState != TelephonyManager.CALL_STATE_RINGING ||
            autoAnswerAttempted || !CellularCallSettings.autoVoiceAnswer(this) ||
            !PhoneAnswerCommand.matches(text)) return
        autoAnswerAttempted = true
        Timber.i("Cellular voice answer recognized: %s", text)
        val result = answerIncomingCellularCall()
        CellularCallDiagnostics.answer = "语音请求：$result"
        callOverlay.updateProbe(CellularCallDiagnostics.answer)
    }

    /** 点击按钮才调用；成功返回不等于电话已接通，需要等 OFFHOOK。 */
    @Suppress("DEPRECATION")
    private fun answerIncomingCellularCall(): String {
        // 优先释放 AudioRecord，避免和系统通话抢麦克风。
        callProbe.stop("接听请求已触发，停止录音")
        val result = when {
            currentCallState != TelephonyManager.CALL_STATE_RINGING -> "来电已结束，未调用接听 API"
            ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS)
                != PackageManager.PERMISSION_GRANTED -> "尚未授权接听电话，请到权限引导页授权"
            else -> {
                val telecom = getSystemService(TelecomManager::class.java)
                if (telecom == null) "TelecomManager 不可用"
                else runCatching {
                    telecom.acceptRingingCall()
                    "已调用接听 API，等待电话进入 OFFHOOK"
                }.getOrElse {
                    Timber.e(it, "Cellular answer call failed")
                    "系统接听异常：${it.javaClass.simpleName}"
                }
            }
        }
        Timber.i("Manual phone answer: %s", result)
        CellularCallDiagnostics.answer = result
        return result
    }

    private fun hasRecordAudio() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}

