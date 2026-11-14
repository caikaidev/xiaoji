package com.fuji.xiaoji.service

import android.Manifest
import android.app.Notification
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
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
    @Volatile private var currentCallState: Int = TelephonyManager.CALL_STATE_IDLE

    override fun onCreate() {
        super.onCreate()
        recoveryPrompt = VoiceRecoveryPrompt(this)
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
        callMonitor = CellularCallMonitor(this) { state ->
            currentCallState = state
            VoiceController.onCellularCallStateChanged(state, ::answerIncomingCellularCall)
        }.also { it.start() }
        updateRecoveryPrompt()
    }

    override fun onKeepAliveStop() {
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

    /** 仅发起接听请求；是否成功必须以后续 OFFHOOK 回调为准。 */
    @Suppress("DEPRECATION")
    private fun answerIncomingCellularCall() {
        if (currentCallState != TelephonyManager.CALL_STATE_RINGING) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS)
            != PackageManager.PERMISSION_GRANTED) {
            Timber.w("Cellular answer blocked: ANSWER_PHONE_CALLS missing")
            return
        }
        val currentState = runCatching {
            getSystemService(TelephonyManager::class.java)?.callState
        }.getOrNull()
        if (currentState != TelephonyManager.CALL_STATE_RINGING) {
            Timber.i("Cellular answer skipped: phone no longer ringing (state=%s)", currentState)
            return
        }
        val telecom = getSystemService(TelecomManager::class.java)
        if (telecom == null) {
            Timber.w("Cellular answer blocked: TelecomManager missing")
            return
        }
        runCatching { telecom.acceptRingingCall() }
            .onSuccess { Timber.i("Cellular answer dispatched, waiting for OFFHOOK confirmation") }
            .onFailure { Timber.e(it, "Cellular answer API failed") }
    }

    private fun hasRecordAudio() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}

