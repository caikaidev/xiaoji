package com.fuji.xiaoji.service

import android.Manifest
import android.app.Notification
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.TelephonyManager
import android.telecom.TelecomManager
import com.fuji.foundation.service.KeepAlive
import com.fuji.foundation.foreground.ForegroundAppMonitor
import androidx.core.content.ContextCompat
import com.fuji.foundation.service.KeepAliveNotification
import com.fuji.foundation.service.KeepAliveService
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.fuji.xiaoji.diagnostics.ServerLogUpload
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.R
import com.fuji.xiaoji.camera.HikVehicleMonitor
import com.fuji.xiaoji.phone.CellularCallDiagnostics
import com.fuji.xiaoji.phone.CellularCallMonitor
import com.fuji.xiaoji.phone.CellularCallSettings
import com.fuji.xiaoji.phone.CallerIdentityLookup
import com.fuji.xiaoji.phone.IncomingCallAnnouncer
import com.fuji.xiaoji.phone.IncomingCallRecognizer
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
    private val mainHandler = Handler(Looper.getMainLooper())
    private var vehicleMonitor: HikVehicleMonitor? = null
    private var callMonitor: CellularCallMonitor? = null
    private lateinit var announcer: IncomingCallAnnouncer
    private lateinit var recognizer: IncomingCallRecognizer

    // 电话生命周期均在主线程串行；generation 避免迟到的来电号码、TTS、ASR 回调污染下一通电话。
    private var callState = TelephonyManager.CALL_STATE_IDLE
    private var callGeneration = 0
    private var lookupGeneration = 0
    private var incomingNumber: String? = null
    private var callerLabel = "有电话"
    private var voiceReleased = false
    private var callerResolved = false
    private var announcementStarted = false
    private var answerRequested = false

    override fun onCreate() {
        super.onCreate()
        recoveryPrompt = VoiceRecoveryPrompt(this)
        announcer = IncomingCallAnnouncer()
        recognizer = IncomingCallRecognizer(
            this,
            onAnswered = ::onAnswerRecognized,
            onRecognized = { text, matched -> CellularCallDiagnostics.recordRecognition(this, text, matched) },
            onStatus = { CellularCallDiagnostics.stage = it },
        )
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
        ForegroundAppMonitor.start(this)
        ServerWebSocket.start(this)
        logUpload.start()
        if (vehicleMonitor == null) vehicleMonitor = HikVehicleMonitor.start(application)
        if (updateJob?.isActive != true) updateJob = scope.launch {
            while (true) {
                kotlinx.coroutines.delay(10 * 60 * 1000L)
                com.fuji.foundation.update.UpdateManager.check(this@XiaojiService)
            }
        }
        businessStarted = true
        microphoneAllowed = micAllowed
        if (!com.fuji.foundation.update.RequiredUpdate.required.value) VoiceController.start(this, micAllowed)
        callMonitor?.stop()
        callMonitor = CellularCallMonitor(this,
            onStateChanged = { state -> mainHandler.post { onCallStateChanged(state) } },
            onIncomingNumber = { number -> mainHandler.post { onIncomingNumber(number) } },
        ).also { it.start() }
        updateRecoveryPrompt()
    }

    override fun onKeepAliveStop() {
        ForegroundAppMonitor.stop()
        vehicleMonitor?.stop()
        vehicleMonitor = null
        businessStarted = false
        callGeneration++
        callState = TelephonyManager.CALL_STATE_IDLE
        answerRequested = false
        endCall()
        CellularCallDiagnostics.finishCall()
        callMonitor?.stop()
        callMonitor = null
        updateJob?.cancel()
        updateJob = null
        recoveryPrompt.stop()
        logUpload.stop()
        ServerWebSocket.stop()
        VoiceController.stop()
    }

    override fun onDestroy() {
        ForegroundAppMonitor.stop()
        vehicleMonitor?.stop()
        vehicleMonitor = null
        businessStarted = false
        callGeneration++
        callState = TelephonyManager.CALL_STATE_IDLE
        answerRequested = false
        endCall()
        CellularCallDiagnostics.finishCall()
        callMonitor?.stop()
        callMonitor = null
        announcer.close()
        updateJob?.cancel()
        updateJob = null
        logUpload.stop()
        scope.cancel()
        recoveryPrompt.close()
        ServerWebSocket.stop()
        VoiceController.stop()
        super.onDestroy()
    }

    private fun onCallStateChanged(state: Int) {
        if (!businessStarted || state == callState) return
        callState = state
        if (state == TelephonyManager.CALL_STATE_RINGING) CellularCallDiagnostics.beginCall()
        CellularCallDiagnostics.state(state)
        val session = ++callGeneration
        VoiceController.onCellularCallStateChanged(state) {
            if (isRinging(session)) {
                voiceReleased = true
                if (CellularCallSettings.autoVoiceAnswer(this)) {
                    if (microphoneAllowed) recognizer.start()
                    else CellularCallDiagnostics.stage = "麦克风前台服务未就绪"
                }
                maybeAnnounce(session)
            }
        }
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                recognizer.stop()
                announcer.stop()
                voiceReleased = false
                callerResolved = false
                announcementStarted = false
                answerRequested = false
                incomingNumber = callMonitor?.recentIncomingNumber()
                callerLabel = "有电话"
                CellularCallDiagnostics.caller = "等待来电号码"
                CellularCallDiagnostics.stage = "收到来电"
                if (incomingNumber != null) {
                    lookupCaller(session)
                } else {
                    mainHandler.postDelayed({
                        if (isRinging(session) && !callerResolved &&
                            incomingNumber == null && !announcementStarted) {
                            lookupCaller(session, allowUnknown = true)
                        }
                    }, CALLER_WAIT_MS)
                }
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                endCall()
                CellularCallDiagnostics.answer = if (answerRequested)
                    "收到 OFFHOOK，电话已进入通话" else "电话已进入通话"
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                endCall()
                CellularCallDiagnostics.stage = "通话结束，恢复普通语音唤醒"
                CellularCallDiagnostics.finishCall()
            }
        }
    }

    private fun isRinging(session: Int): Boolean =
        businessStarted && callGeneration == session &&
            callState == TelephonyManager.CALL_STATE_RINGING

    private fun onIncomingNumber(number: String) {
        if (callState != TelephonyManager.CALL_STATE_RINGING ||
            number.isBlank() || announcementStarted || number == incomingNumber) return
        incomingNumber = number
        CellularCallDiagnostics.caller = "已收到号码，正在匹配通讯录"
        lookupCaller(callGeneration)
    }

    private fun lookupCaller(session: Int, allowUnknown: Boolean = false) {
        if (!isRinging(session) || announcementStarted) return
        val number = incomingNumber
        if (number == null && !allowUnknown) return
        val request = ++lookupGeneration
        scope.launch {
            val label = withContext(Dispatchers.IO) {
                CallerIdentityLookup.label(this@XiaojiService, number)
            }
            if (!isRinging(session) || announcementStarted || request != lookupGeneration) return@launch
            callerLabel = label
            callerResolved = true
            CellularCallDiagnostics.caller = when (label) {
                "有电话" -> "无法读取号码，使用通用提示"
                "陌生号码" -> "号码未匹配到联系人"
                else -> "已匹配通讯录联系人"
            }
            maybeAnnounce(session)
        }
    }

    private fun maybeAnnounce(session: Int) {
        if (!isRinging(session) || answerRequested || !voiceReleased || !callerResolved ||
            announcementStarted) return
        announcementStarted = true
        if (!CellularCallSettings.autoVoiceAnswer(this)) {
            CellularCallDiagnostics.stage = "自动语音接听已关闭"
            return
        }
        announcer.play(callerLabel, onPlaybackStarted = {
            CellularCallDiagnostics.trace("tts_playback_started", "played=true")
        }) { played ->
            if (!isRinging(session) || answerRequested) return@play
            CellularCallDiagnostics.trace("tts_finished", "played=$played")
            recognizer.onAnnouncementFinished()
        }
    }

    /** 只接受当前来电的一次最终识别结果，不经过 HTTP、WS 或 LLM。 */
    @Suppress("DEPRECATION")
    private fun onAnswerRecognized() {
        if (!businessStarted || callState != TelephonyManager.CALL_STATE_RINGING ||
            answerRequested || !CellularCallSettings.autoVoiceAnswer(this)) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS)
            != PackageManager.PERMISSION_GRANTED) {
            CellularCallDiagnostics.answer = "缺少接听电话权限"
            return
        }
        val telephony = getSystemService(TelephonyManager::class.java)
        if (telephony?.callState != TelephonyManager.CALL_STATE_RINGING) {
            CellularCallDiagnostics.answer = "电话已停止响铃，取消接听"
            return
        }
        val telecom = getSystemService(TelecomManager::class.java)
        if (telecom == null) {
            CellularCallDiagnostics.answer = "系统电话服务不可用"
            return
        }
        answerRequested = true
        // 先停播报并释放麦克风，再交给系统接听。
        announcer.stop()
        recognizer.stop()
        runCatching { telecom.acceptRingingCall() }
            .onSuccess {
                CellularCallDiagnostics.answer = "已请求接听，等待 OFFHOOK 确认"
            }
            .onFailure {
                CellularCallDiagnostics.answer = "接听 API 失败：${it.javaClass.simpleName}"
                Timber.tag("CellularCallDiag").w(it, "acceptRingingCall failed")
            }
    }

    private fun endCall() {
        lookupGeneration++
        recognizer.stop()
        announcer.stop()
        incomingNumber = null
        callerResolved = false
        voiceReleased = false
        announcementStarted = false
    }

    private companion object {
        const val CALLER_WAIT_MS = 1_800L
    }

    private fun hasRecordAudio() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}

