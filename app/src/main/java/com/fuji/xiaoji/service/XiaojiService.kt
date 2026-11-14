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
import com.fuji.xiaoji.phone.IncomingCallerNumberHub
import com.fuji.xiaoji.phone.CallerIdentityLookup
import com.fuji.xiaoji.phone.IncomingCallAnnouncer
import com.fuji.xiaoji.phone.IncomingCallSessionRegistry
import com.fuji.xiaoji.phone.CellularSpeakerRouteProbe
import com.fuji.xiaoji.websocket.IncomingCallVoiceGateway
import kotlinx.coroutines.withContext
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
    private lateinit var callAnnouncer: IncomingCallAnnouncer
    private lateinit var speakerProbe: CellularSpeakerRouteProbe
    private var callerLookupGeneration = 0
    private lateinit var callGateway: IncomingCallVoiceGateway
    private var currentCallId: String? = null
    private var incomingNumber: String? = null
    private var voiceReleasedForCall = false
    private var callerResolved = false
    private var callAnnouncementStarted = false
    private var callerLabel = "有电话"
    private val mainHandler = Handler(Looper.getMainLooper())
    private var shownForCurrentCall = false
    private var autoAnswerAttempted = false
    private var phoneEventGeneration = 0
    @Volatile private var currentCallState: Int = TelephonyManager.CALL_STATE_IDLE

    override fun onCreate() {
        super.onCreate()
        recoveryPrompt = VoiceRecoveryPrompt(this)
        callOverlay = CellularCallOverlay(this)
        speakerProbe = CellularSpeakerRouteProbe(this) { text ->
            callOverlay.updateSpeaker(text)
        }
        callAnnouncer = IncomingCallAnnouncer(this)
        callGateway = IncomingCallVoiceGateway(this) { message ->
            CellularCallDiagnostics.probe = message
            callOverlay.updateProbe(message)
        }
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
        IncomingCallerNumberHub.listener = { number ->
            mainHandler.post { onIncomingCallerNumber(number) }
        }
        callMonitor = CellularCallMonitor(this, { state ->
            mainHandler.post { onCellularCallState(state) }
        }, { number ->
            IncomingCallerNumberHub.publish(number)
        }).also { it.start() }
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
            if (businessStarted && currentCallState == TelephonyManager.CALL_STATE_RINGING &&
                eventId == phoneEventGeneration) {
                voiceReleasedForCall = true
                maybeAnnounceCall(eventId)
            }
        }
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> if (!shownForCurrentCall) {
                shownForCurrentCall = true
                autoAnswerAttempted = false
                callerResolved = false
                voiceReleasedForCall = false
                callAnnouncementStarted = false
                currentCallId = IncomingCallSessionRegistry.open()
                incomingNumber = IncomingCallerNumberHub.recent() ?: callMonitor?.recentIncomingNumber()
                callerLabel = "有电话"
                if (!callOverlay.showCall(::answerIncomingCellularCall, ::startCellularAudioProbe) {
                        callProbe.stop("已手动关闭测试弹框")
                        callAnnouncer.stop()
                        callGateway.stop()
                        IncomingCallSessionRegistry.cancelRequest()
                        autoAnswerAttempted = true
                    }) {
                    Timber.w("Call event received but no overlay; inspect vivo overlay permission")
                }
                // 已拿到号码就立即查询；广播可能晚于 RINGING，最长 1.8 秒无号码再降级。
                if (!incomingNumber.isNullOrBlank()) {
                    resolveCaller(eventId)
                } else {
                    CellularCallDiagnostics.callerMatch = "等待读取来电号码（最多 1.8 秒）"
                    mainHandler.postDelayed({
                        if (businessStarted && currentCallState == TelephonyManager.CALL_STATE_RINGING &&
                            eventId == phoneEventGeneration && !callAnnouncementStarted &&
                            !callerResolved) {
                            resolveCaller(eventId, allowUnknown = true)
                        }
                    }, CALLER_NUMBER_GRACE_MS)
                }
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                endCurrentCallAutomation()
                autoAnswerAttempted = true
                callOverlay.dismiss()
                shownForCurrentCall = true
                CellularCallDiagnostics.answer = "收到 OFFHOOK 回调"
                // HTTP/WS 均不可用时也能验证；由用户在通话中点击按钮请求免提。
                if (!callOverlay.showSpeakerTest(::requestSpeakerTest, ::restoreSpeakerTest)) {
                    Timber.w("OFFHOOK observed but speaker test overlay not visible")
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                speakerProbe.onCallEnded()
                endCurrentCallAutomation()
                autoAnswerAttempted = false
                callProbe.stop("来电结束，停止测试并释放麦克风")
                callOverlay.dismiss()
                shownForCurrentCall = false
            }
        }
    }

    private fun onIncomingCallerNumber(number: String) {
        if (currentCallState == TelephonyManager.CALL_STATE_RINGING && !callAnnouncementStarted &&
            number.isNotBlank() && incomingNumber != number) {
            incomingNumber = number
            CellularCallDiagnostics.callerMatch = "已收到来电号码，正在匹配本机联系人"
            // 号码事件触发查询；取消较早的未知号码结果，不再只依赖一个 650ms 定时点。
            resolveCaller(phoneEventGeneration)
        }
    }

    private fun resolveCaller(eventId: Int, allowUnknown: Boolean = false) {
        if (!businessStarted || currentCallState != TelephonyManager.CALL_STATE_RINGING ||
            eventId != phoneEventGeneration || callAnnouncementStarted) return
        val number = incomingNumber
        if (number.isNullOrBlank() && !allowUnknown) return
        val lookup = ++callerLookupGeneration
        scope.launch {
            val label = withContext(Dispatchers.IO) {
                CallerIdentityLookup.label(this@XiaojiService, number)
            }
            if (!businessStarted || currentCallState != TelephonyManager.CALL_STATE_RINGING ||
                eventId != phoneEventGeneration || lookup != callerLookupGeneration ||
                callAnnouncementStarted) return@launch
            callerLabel = label
            callerResolved = true
            CellularCallDiagnostics.callerMatch = when (label) {
                "有电话" -> "号码不可用"
                "陌生号码" -> "未匹配联系人"
                else -> "已匹配本机联系人"
            }
            callOverlay.updateCaller(label)
            maybeAnnounceCall(eventId)
        }
    }

    private fun maybeAnnounceCall(eventId: Int) {
        if (callAnnouncementStarted || !voiceReleasedForCall || !callerResolved ||
            eventId != phoneEventGeneration ||
            currentCallState != TelephonyManager.CALL_STATE_RINGING) return
        callAnnouncementStarted = true
        if (!CellularCallSettings.autoVoiceAnswer(this)) {
            callOverlay.updateProbe("诊断页已关闭来电自动播报和识别")
            return
        }
        val label = callerLabel
        CellularCallDiagnostics.probe = "正在播报来电提示"
        callOverlay.updateProbe("正在播报：${if (label == "有电话") "有电话打进来了" else "$label 来电"}，是否接听？")
        callAnnouncer.play(label) { played ->
            if (!businessStarted || currentCallState != TelephonyManager.CALL_STATE_RINGING ||
                eventId != phoneEventGeneration || autoAnswerAttempted) return@play
            CellularCallDiagnostics.probe = if (played) "来电播报完成，准备监听" else "来电播报失败，直接进入监听"
            // 防止 ASR 采到 TTS 的末尾。
            mainHandler.postDelayed({
                if (businessStarted && currentCallState == TelephonyManager.CALL_STATE_RINGING &&
                    eventId == phoneEventGeneration && !autoAnswerAttempted)
                    startCellularAudioProbe(auto = true)
            }, 220L)
        }
    }

    private fun endCurrentCallAutomation() {
        callerLookupGeneration++
        callAnnouncer.stop()
        callGateway.stop()
        callProbe.stop("本次来电自动语音会话已结束")
        IncomingCallSessionRegistry.close()
        IncomingCallerNumberHub.clear()
        currentCallId = null
        incomingNumber = null
        callerResolved = false
        voiceReleasedForCall = false
        callAnnouncementStarted = false
    }

    override fun onKeepAliveStop() {
        speakerProbe.onCallEnded()
        endCurrentCallAutomation()
        IncomingCallerNumberHub.listener = null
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
        speakerProbe.onCallEnded()
        endCurrentCallAutomation()
        IncomingCallerNumberHub.listener = null
        callAnnouncer.close()
        callGateway.close()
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

    /** 只在通话建立后由用户点击测试；使用普通 AudioManager，完全不依赖 HTTP/WS。 */
    private fun requestSpeakerTest(): String =
        if (businessStarted && currentCallState == TelephonyManager.CALL_STATE_OFFHOOK)
            speakerProbe.requestSpeaker() else "当前不在通话中，免提测试已拒绝"

    private fun restoreSpeakerTest(): String = speakerProbe.restoreDefault()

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

    /** 识别文字只提交服务器，绝不直接接听；服务端 WS 指令必须携带本次 callSessionId。 */
    private fun onVoiceAnswerRecognized(text: String) {
        val callId = currentCallId ?: return
        if (!businessStarted || currentCallState != TelephonyManager.CALL_STATE_RINGING ||
            autoAnswerAttempted || !CellularCallSettings.autoVoiceAnswer(this)) return
        autoAnswerAttempted = true
        Timber.i("Incoming call voice answer captured: accepted=%s", PhoneAnswerCommand.matches(text))
        callGateway.submit(callId, text)
    }

    /** 点击按钮才调用；成功返回不等于电话已接通，需要等 OFFHOOK。 */
    @Suppress("DEPRECATION")
    private fun answerIncomingCellularCall(): String {
        // 人工操作优先，撤销 TTS、ASR 与过期 WS 请求。
        autoAnswerAttempted = true
        callAnnouncer.stop()
        callGateway.stop()
        IncomingCallSessionRegistry.cancelRequest()
        callProbe.stop("人工接听，停止录音")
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

    private companion object {
        const val CALLER_NUMBER_GRACE_MS = 1_800L
    }

    private fun hasRecordAudio() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}

