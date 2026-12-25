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
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.device.AppDeviceIdentity
import com.fuji.xiaoji.websocket.ServerEndpointSettings
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.fuji.xiaoji.websocket.RemoteAnswer
import com.fuji.xiaoji.diagnostics.ServerLogUpload
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.R
import com.fuji.xiaoji.camera.HikVehicleMonitor
import com.fuji.xiaoji.camera.HikVehicleInfoProvider
import com.fuji.xiaoji.phone.CellularCallDiagnostics
import com.fuji.xiaoji.phone.CellularCallMonitor
import com.fuji.xiaoji.phone.CellularCallSettings
import com.fuji.xiaoji.phone.CallerIdentityLookup
import com.fuji.xiaoji.phone.IncomingCallAnnouncer
import com.fuji.xiaoji.phone.IncomingCallDecision
import com.fuji.xiaoji.phone.IncomingCallRecognizer
import com.fuji.xiaoji.phone.ServerIncomingCallClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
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
    private val incomingCallClient by lazy { ServerIncomingCallClient() }

    private enum class ServerCallGateState { IDLE, PENDING, ALLOWED, DENIED }

    // 电话生命周期均在主线程串行；generation 避免迟到的来电号码、TTS、ASR、上报回调污染下一通电话。
    private var callState = TelephonyManager.CALL_STATE_IDLE
    private var callGeneration = 0
    private var lookupGeneration = 0
    private var incomingNumber: String? = null
    private var callerLabel = "有电话"
    private var voiceReleased = false
    private var callerResolved = false
    private var announcementStarted = false
    private var answerRequested = false
    private var ringingSince = 0L
    private var reportedNumber: String? = null
    private var serverCallGateState = ServerCallGateState.IDLE
    private var serverCallDecision: IncomingCallDecision? = null
    private var pendingWsListenWake = false
    private var incomingCallReportJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        recoveryPrompt = VoiceRecoveryPrompt(this)
        announcer = IncomingCallAnnouncer()
        recognizer = IncomingCallRecognizer(
            this,
            onAnswered = ::onAnswerRecognized,
            onRecognized = { text, matched -> CellularCallDiagnostics.recordRecognition(this, text, matched) },
            onStatus = { CellularCallDiagnostics.stage = it },
            onRejected = if (BuildConfig.INCOMING_CALL_SERVER_GATE) ::onRejectRecognized else null,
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
        if (!businessStarted) HikVehicleInfoProvider.refresh(application)
        if (updateJob?.isActive != true) updateJob = scope.launch {
            val automatic = com.fuji.foundation.Foundation.updateConfig?.automaticDownload == true
            // 车机后台启动后立即检查；司机端保持原有周期和启动时序。
            if (automatic) com.fuji.foundation.update.UpdateManager.check(this@XiaojiService)
            while (true) {
                kotlinx.coroutines.delay(10 * 60 * 1000L)
                com.fuji.foundation.update.UpdateManager.check(this@XiaojiService)
            }
        }
        businessStarted = true
        microphoneAllowed = micAllowed
        ServerWebSocket.ttsListenInterceptor = ::onWsTtsListenFinished
        if (BuildConfig.FLAVOR == "driver") ServerWebSocket.remoteAnswerHandler = ::onRemoteAnswer
        if (!com.fuji.foundation.update.RequiredUpdate.required.value) VoiceController.start(this, micAllowed)
        callMonitor?.stop()
        callMonitor = CellularCallMonitor(this,
            onStateChanged = { state -> mainHandler.post { onCallStateChanged(state) } },
            onIncomingNumber = { number -> mainHandler.post { onIncomingNumber(number) } },
        ).also { it.start() }
        updateRecoveryPrompt()
    }

    override fun onKeepAliveStop() {
        ServerWebSocket.ttsListenInterceptor = null
        ServerWebSocket.remoteAnswerHandler = null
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
        ServerWebSocket.ttsListenInterceptor = null
        ServerWebSocket.remoteAnswerHandler = null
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
                if (!BuildConfig.INCOMING_CALL_SERVER_GATE) {
                    if (CellularCallSettings.autoVoiceAnswer(this)) {
                        if (microphoneAllowed) recognizer.start()
                        else CellularCallDiagnostics.stage = "麦克风前台服务未就绪"
                    }
                    maybeAnnounce(session)
                } else {
                    if (pendingWsListenWake) {
                        pendingWsListenWake = false
                        startIncomingCallRecognizerForListen()
                    } else {
                        maybeStartDriverCallVoice(session)
                    }
                }
            }
        }
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                incomingCallReportJob?.cancel()
                incomingCallReportJob = null
                recognizer.stop()
                announcer.stop()
                voiceReleased = false
                callerResolved = false
                announcementStarted = false
                answerRequested = false
                serverCallGateState = if (BuildConfig.INCOMING_CALL_SERVER_GATE) {
                    ServerCallGateState.PENDING
                } else {
                    ServerCallGateState.IDLE
                }
                serverCallDecision = null
                ringingSince = System.currentTimeMillis()
                reportedNumber = null
                incomingNumber = callMonitor?.recentIncomingNumber()
                callerLabel = "有电话"
                CellularCallDiagnostics.caller = "等待来电号码"
                CellularCallDiagnostics.stage = if (BuildConfig.INCOMING_CALL_SERVER_GATE) {
                    "收到来电，等待上报后端确认"
                } else {
                    "收到来电"
                }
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
        CellularCallDiagnostics.caller = "已收到来电号码"
        lookupCaller(callGeneration)
    }

    private fun lookupCaller(session: Int, allowUnknown: Boolean = false) {
        if (!isRinging(session) || announcementStarted) return
        val number = incomingNumber
        if (number == null && !allowUnknown) return
        if (BuildConfig.INCOMING_CALL_SERVER_GATE) {
            if (number.isNullOrBlank()) {
                CellularCallDiagnostics.stage = "未获取来电号码，暂不上报"
                return
            }
            CellularCallDiagnostics.caller = "已收到来电号码"
            reportIncomingCallToServer(session, number)
            return
        }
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

    /** 司机端：来电为个人手机，必须先上报后端并等待返回是否开启语音接听。 */
    private fun reportIncomingCallToServer(session: Int, number: String) {
        if (!isRinging(session)) return
        incomingCallReportJob?.cancel()
        reportedNumber = null
        CellularCallDiagnostics.stage = "正在上报来电，等待后端确认"
        incomingCallReportJob = scope.launch {
            try {
                val equipCode = AppDeviceIdentity.equipCode(this@XiaojiService)
                val baseUrl = ServerEndpointSettings.httpUrl(this@XiaojiService)
                val decision = incomingCallClient.reportCancellable(
                    baseUrl = baseUrl,
                    equipCode = equipCode,
                    phone = number,
                )
                if (!isRinging(session)) return@launch
                if (incomingNumber != number) return@launch
                reportedNumber = number
                if (decision.vehicleTts) {
                    serverCallGateState = ServerCallGateState.DENIED
                    CellularCallDiagnostics.stage = "来电上报成功，车机播报由后端下发"
                    CellularCallDiagnostics.trace("incoming_report_decision", "target=vehicle")
                    return@launch
                }
                if (!decision.enableAnswer) {
                    serverCallGateState = ServerCallGateState.DENIED
                    serverCallDecision = decision
                    CellularCallDiagnostics.stage = "来电已上报，手机本地语音监听未开启"
                    CellularCallDiagnostics.trace("incoming_report_decision", "enableAnswer=false")
                    return@launch
                }
                serverCallGateState = ServerCallGateState.ALLOWED
                serverCallDecision = decision
                CellularCallDiagnostics.stage = "后端已开启来电语音接听"
                CellularCallDiagnostics.trace(
                    "incoming_report_decision",
                    "enableAnswer=true listen=${decision.listen} hasContent=${decision.announcement != null}",
                )
                maybeStartDriverCallVoice(session)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!isRinging(session)) return@launch
                serverCallGateState = ServerCallGateState.DENIED
                CellularCallDiagnostics.stage = "来电上报失败，保持人工接听"
                CellularCallDiagnostics.trace("incoming_report_failed", error.javaClass.simpleName)
                Timber.tag("CellularCallDiag").w("来电上报失败：%s", error.javaClass.simpleName)
            }
        }
    }

    /** 司机端收到后端开启确认且普通唤醒已释放麦克风后，启动来电播报与讯飞接听/拒接监听。 */
    private fun maybeStartDriverCallVoice(session: Int) {
        if (!isRinging(session) || answerRequested || !voiceReleased ||
            serverCallGateState != ServerCallGateState.ALLOWED || announcementStarted
        ) return
        announcementStarted = true
        if (!CellularCallSettings.autoVoiceAnswer(this)) {
            CellularCallDiagnostics.stage = "自动语音接听已关闭"
            return
        }
        val decision = serverCallDecision
        val listenAfterTts = decision?.listen == true
        if (!listenAfterTts) {
            startIncomingCallRecognizer()
        }
        val onStarted = {
            CellularCallDiagnostics.trace("tts_playback_started", "played=true")
        }
        val onFinished: (Boolean) -> Unit = { played ->
            if (isRinging(session) && !answerRequested) {
                CellularCallDiagnostics.trace("tts_finished", "played=$played")
                if (listenAfterTts && !recognizer.isActive) {
                    startIncomingCallRecognizer()
                }
                recognizer.onAnnouncementFinished()
            }
        }
        val customText = decision?.announcement
        if (customText != null) {
            announcer.playText(customText, onPlaybackStarted = onStarted, onFinished = onFinished)
        } else {
            announcer.play(callerLabel, onPlaybackStarted = onStarted, onFinished = onFinished)
        }
    }

    private fun startIncomingCallRecognizer() {
        if (microphoneAllowed) {
            recognizer.start()
        } else {
            CellularCallDiagnostics.stage = "麦克风前台服务未就绪"
        }
    }

    /**
     * WS 下发 cmdType=tts 且 listen=true 播报完成时的回调：
     * - 非响铃状态返回 false，由 ServerWebSocket 调用 VoiceController.wakeFromTtsListen() 唤起讯飞听写；
     * - 司机端响铃中：若未被后端拒绝为私人来电，则立即唤起/延续来电讯飞监听（接听/拒接）。
     */
    private fun onWsTtsListenFinished(): Boolean {
        if (!businessStarted || callState != TelephonyManager.CALL_STATE_RINGING) return false
        if (!BuildConfig.INCOMING_CALL_SERVER_GATE) {
            // 车机端响铃中已有本机来电监听，避免同时触发普通语音浮层。
            return true
        }
        if (answerRequested || serverCallGateState == ServerCallGateState.DENIED ||
            !CellularCallSettings.autoVoiceAnswer(this)
        ) {
            return true
        }
        serverCallGateState = ServerCallGateState.ALLOWED
        announcementStarted = true
        announcer.stop()
        if (!voiceReleased) {
            pendingWsListenWake = true
            CellularCallDiagnostics.stage = "TTS 播报完成，等待释放麦克风后唤起讯飞"
            return true
        }
        startIncomingCallRecognizerForListen()
        return true
    }

    private fun startIncomingCallRecognizerForListen() {
        if (microphoneAllowed) {
            if (!recognizer.isActive) recognizer.start()
            recognizer.onAnnouncementFinished()
            CellularCallDiagnostics.stage = "TTS 播报完成，讯飞已唤起监听接听/拒接"
        } else {
            CellularCallDiagnostics.stage = "麦克风前台服务未就绪"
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

    /** HTTP 返回的开关控制手机本地听写，车机确认后的接听指令独立校验。 */
    private fun onRemoteAnswer(answer: RemoteAnswer): String {
        check(businessStarted && callState == TelephonyManager.CALL_STATE_RINGING) { "当前没有响铃来电" }
        check(!answerRequested) { "本次来电已处理" }
        check(CellularCallSettings.autoVoiceAnswer(this)) { "语音接听已关闭" }
        check(reportedNumber != null && reportedNumber == incomingNumber) { "本次来电尚未上报成功" }
        check(answer.matches(incomingNumber, ringingSince, System.currentTimeMillis())) { "号码不匹配或指令已过期" }
        CellularCallDiagnostics.trace("ws_answer", "validated")
        check(requestAnswer()) { CellularCallDiagnostics.answer }
        return "已请求接听，等待 OFFHOOK 确认"
    }

    private fun onAnswerRecognized() {
        if (!businessStarted || callState != TelephonyManager.CALL_STATE_RINGING ||
            answerRequested || !CellularCallSettings.autoVoiceAnswer(this)) return
        requestAnswer()
    }

    @Suppress("DEPRECATION")
    private fun requestAnswer(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS)
            != PackageManager.PERMISSION_GRANTED) {
            CellularCallDiagnostics.answer = "缺少接听电话权限"
            return false
        }
        val telephony = getSystemService(TelephonyManager::class.java)
        if (telephony?.callState != TelephonyManager.CALL_STATE_RINGING) {
            CellularCallDiagnostics.answer = "电话已停止响铃，取消接听"
            return false
        }
        val telecom = getSystemService(TelecomManager::class.java)
        if (telecom == null) {
            CellularCallDiagnostics.answer = "系统电话服务不可用"
            return false
        }
        answerRequested = true
        // 先停播报并释放麦克风，再交给系统接听。
        announcer.stop()
        recognizer.stop()
        return runCatching { telecom.acceptRingingCall() }
            .onSuccess {
                CellularCallDiagnostics.answer = "已请求接听，等待 OFFHOOK 确认"
            }
            .onFailure {
                answerRequested = false
                CellularCallDiagnostics.answer = "接听 API 失败：${it.javaClass.simpleName}"
                Timber.tag("CellularCallDiag").w(it, "acceptRingingCall failed")
            }.isSuccess
    }

    /** 司机端命中明确拒接/挂断口令后调用系统接口拒接当前响铃来电。 */
    @Suppress("DEPRECATION")
    private fun onRejectRecognized() {
        if (!businessStarted || callState != TelephonyManager.CALL_STATE_RINGING ||
            answerRequested || !CellularCallSettings.autoVoiceAnswer(this)) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            CellularCallDiagnostics.answer = "当前系统版本不支持语音拒接"
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS)
            != PackageManager.PERMISSION_GRANTED) {
            CellularCallDiagnostics.answer = "缺少接听/挂断电话权限"
            return
        }
        val telephony = getSystemService(TelephonyManager::class.java)
        if (telephony?.callState != TelephonyManager.CALL_STATE_RINGING) {
            CellularCallDiagnostics.answer = "电话已停止响铃，取消拒接"
            return
        }
        val telecom = getSystemService(TelecomManager::class.java)
        if (telecom == null) {
            CellularCallDiagnostics.answer = "系统电话服务不可用"
            return
        }
        answerRequested = true
        announcer.stop()
        recognizer.stop()
        runCatching { telecom.endCall() }
            .onSuccess { ended ->
                CellularCallDiagnostics.answer = if (ended) "已请求拒接，等待挂断确认" else "系统未执行拒接，请手动操作"
            }
            .onFailure {
                CellularCallDiagnostics.answer = "拒接 API 失败：${it.javaClass.simpleName}"
                Timber.tag("CellularCallDiag").w(it, "endCall failed")
            }
    }

    private fun endCall() {
        incomingCallReportJob?.cancel()
        incomingCallReportJob = null
        lookupGeneration++
        recognizer.stop()
        announcer.stop()
        incomingNumber = null
        reportedNumber = null
        ringingSince = 0L
        callerResolved = false
        voiceReleased = false
        announcementStarted = false
        serverCallGateState = ServerCallGateState.IDLE
        serverCallDecision = null
        pendingWsListenWake = false
    }

    private companion object {
        const val CALLER_WAIT_MS = 1_800L
    }

    private fun hasRecordAudio() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}

