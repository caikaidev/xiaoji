package com.fuji.xiaoji.settings

import android.os.Bundle
import android.text.format.DateFormat
import android.widget.TextView
import android.widget.RadioGroup
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fuji.foundation.service.KeepAlive
import com.fuji.xiaoji.AppHostActivity
import com.fuji.xiaoji.R
import com.fuji.xiaoji.location.LocationSamplingService
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.service.XiaojiService
import com.fuji.xiaoji.voice.ManualVoiceSettings
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.voice.WakeSensitivity
import com.fuji.xiaoji.voice.WakeSensitivitySettings
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

class VoiceSettingsActivity : AppHostActivity() {
    private lateinit var serviceStatus: TextView
    private lateinit var toggleService: MaterialButton
    private lateinit var voiceStatus: TextView
    private lateinit var voiceResult: TextView
    private lateinit var timeout: MaterialButton
    private lateinit var sensitivity: RadioGroup
    private lateinit var sensitivityStatus: TextView
    private val refreshService = Runnable { refresh() }

    override fun onResume() {
        super.onResume()
        DebugSettingsAccess.allowPage(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!DebugSettingsAccess.allowPage(this)) return
        if (permissionGateBlocked) return
        showSettingsPage(R.string.settings_voice_title, R.layout.settings_voice)
        serviceStatus = findViewById(R.id.service_status)
        toggleService = findViewById(R.id.toggle_service)
        voiceStatus = findViewById(R.id.voice_status)
        voiceResult = findViewById(R.id.voice_result)
        timeout = findViewById(R.id.manual_voice_timeout)
        sensitivity = findViewById(R.id.wake_sensitivity)
        sensitivityStatus = findViewById(R.id.wake_sensitivity_status)
        refreshSensitivity(VoiceController.state.value)
        sensitivity.setOnCheckedChangeListener { _, checked ->
            val value = when (checked) {
                R.id.wake_sensitive -> WakeSensitivity.SENSITIVE
                R.id.wake_balanced -> WakeSensitivity.BALANCED
                R.id.wake_strict -> WakeSensitivity.STRICT
                else -> return@setOnCheckedChangeListener
            }
            VoiceController.selectWakeSensitivity(this, value)
            refreshSensitivity(VoiceController.state.value)
        }
        timeout.setOnClickListener { ManualVoiceSettings.showDialog(this, ::refreshTimeout) }
        toggleService.setOnClickListener {
            if (KeepAlive.isRunning(this, XiaojiService::class.java)) {
                LocationSamplingService.stop(this)
                KeepAlive.stop(this, XiaojiService::class.java)
            } else if (StartupPermissions.requireReady(this)) {
                KeepAlive.start(this, XiaojiService::class.java)
                LocationSamplingService.startIfAllowed(this)
            }
            toggleService.removeCallbacks(refreshService)
            toggleService.postDelayed(refreshService, 300)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VoiceController.state.collect {
                    render(it)
                    refresh()
                }
            }
        }
    }

    override fun refresh() {
        if (!::serviceStatus.isInitialized || permissionGateBlocked) return
        val running = KeepAlive.isRunning(this, XiaojiService::class.java)
        serviceStatus.setText(if (running) R.string.service_running else R.string.service_stopped)
        toggleService.setText(if (running) R.string.action_stop_service else R.string.action_start_service)
        refreshTimeout()
    }

    private fun refreshTimeout() {
        timeout.text = getString(R.string.settings_timeout_value, ManualVoiceSettings.timeoutMs(this) / 60_000L)
    }

    private fun refreshSensitivity(state: VoiceController.UiState) {
        val selected = WakeSensitivitySettings.selected(this)
        val checked = when (selected) {
            WakeSensitivity.SENSITIVE -> R.id.wake_sensitive
            WakeSensitivity.BALANCED -> R.id.wake_balanced
            WakeSensitivity.STRICT -> R.id.wake_strict
        }
        if (sensitivity.checkedRadioButtonId != checked) sensitivity.check(checked)
        val applied = state.appliedWakeThreshold
        sensitivityStatus.text = when {
            applied == selected.threshold -> "已生效：${selected.label}（$applied）"
            state.status == VoiceController.Status.ERROR -> "已保存，语音服务暂未就绪，请查看日志"
            applied == null -> "已保存，等待语音服务就绪"
            else -> "已保存，当前门限 $applied，本轮结束后生效"
        }
    }

    private fun render(state: VoiceController.UiState) {
        refreshSensitivity(state)
        val status = getString(when (state.status) {
            VoiceController.Status.IDLE -> R.string.voice_idle
            VoiceController.Status.NOT_CONFIGURED -> R.string.voice_not_configured
            VoiceController.Status.NO_PERMISSION -> R.string.voice_no_permission
            VoiceController.Status.NO_MIC_ACCESS -> R.string.voice_no_mic_access
            VoiceController.Status.PREPARING -> R.string.voice_preparing
            VoiceController.Status.WAITING_WAKE -> R.string.voice_waiting_wake
            VoiceController.Status.ERROR -> R.string.voice_error
        }, VoiceController.keywordLabel)
        voiceStatus.text = if (state.error != null) "$status\n${state.error}" else status
        val wake = state.lastWake
        voiceResult.text = (if (wake == null) getString(R.string.voice_wake_none) else getString(
            R.string.voice_wake_last,
            DateFormat.format("HH:mm:ss", wake.atMillis), wake.keyword ?: "-", wake.score?.toString() ?: "-", wake.count,
        )) + state.lastQuery?.let { "\n" + getString(R.string.voice_query_last, it) }.orEmpty() +
            state.lastAnswer?.let { "\n" + getString(R.string.voice_answer_last, it) }.orEmpty()
    }

    override fun onDestroy() {
        if (::toggleService.isInitialized) toggleService.removeCallbacks(refreshService)
        super.onDestroy()
    }
}
