package com.fuji.xiaoji

import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.permission.StartupPermissionActivity
import com.fuji.foundation.permission.checklist.PermissionChecklist
import com.fuji.foundation.permission.checklist.ChecklistState
import com.fuji.foundation.service.KeepAlive
import com.fuji.foundation.update.UpdateManager
import com.fuji.xiaoji.diagnostics.DiagnosticsActivity
import com.fuji.xiaoji.camera.CameraMode
import com.fuji.xiaoji.camera.CameraPreviewController
import com.fuji.xiaoji.location.LocationSamplingService
import com.fuji.xiaoji.service.XiaojiService
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.fuji.xiaoji.websocket.WebSocketSettingsDialog
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.web.HomePageSettings
import com.fuji.xiaoji.web.HomePageSettingsDialog
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

class SettingsActivity : AppHostActivity() {

    private lateinit var serviceStatus: TextView
    private lateinit var permissionStatus: TextView
    private lateinit var toggleService: MaterialButton
    private lateinit var voiceStatus: TextView
    private lateinit var voiceResult: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (permissionGateBlocked) return
        setContentView(R.layout.activity_settings)
        findViewById<TextView>(R.id.app_build_info).text = getString(
            R.string.app_build_info_format,
            BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, BuildConfig.BUILD_TYPE,
            BuildConfig.BUILD_TIME, BuildConfig.BUILD_ID, BuildConfig.BUILD_COMMIT,
        )
        findViewById<MaterialButton>(R.id.settings_back).setOnClickListener { finish() }
        refreshHomeUrl()
        findViewById<MaterialButton>(R.id.home_url_settings).setOnClickListener {
            HomePageSettingsDialog.show(this) { refreshHomeUrl() }
        }
        findViewById<MaterialButton>(R.id.manual_voice_timeout).setOnClickListener {
            com.fuji.xiaoji.voice.ManualVoiceSettings.showDialog(this)
        }
        serviceStatus = findViewById(R.id.service_status)
        permissionStatus = findViewById(R.id.permission_status)
        toggleService = findViewById(R.id.toggle_service)
        voiceStatus = findViewById(R.id.voice_status)
        voiceResult = findViewById(R.id.voice_result)
        findViewById<MaterialButton>(R.id.open_diagnostics).setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }

        toggleService.setOnClickListener {
            if (KeepAlive.isRunning(this, XiaojiService::class.java)) {
                LocationSamplingService.stop(this)
                KeepAlive.stop(this, XiaojiService::class.java)
            } else if (StartupPermissions.requireReady(this)) {
                KeepAlive.start(this, XiaojiService::class.java)
                LocationSamplingService.startIfAllowed(this)
            }
            toggleService.postDelayed({ refresh() }, 300)
        }
        findViewById<MaterialButton>(R.id.check_permissions).setOnClickListener {
            startActivity(Intent(this, StartupPermissionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        }
        findViewById<MaterialButton>(R.id.background_power_settings).setOnClickListener {
            startActivity(Intent(this, StartupPermissionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        }
        findViewById<MaterialButton>(R.id.open_camera).setOnClickListener {
            runCatching { CameraPreviewController.open(this, CameraMode.OVERVIEW) }.onFailure {
                android.widget.Toast.makeText(this, "摄像头页面暂不可用，请稍后重试", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.check_update).setOnClickListener {
            UpdateManager.checkAndPrompt(this, silent = false)
        }
        findViewById<MaterialButton>(R.id.websocket_settings).setOnClickListener {
            WebSocketSettingsDialog.show(this)
        }
        findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.websocket_encryption).apply {
            isChecked = ServerWebSocket.encryptionEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                ServerWebSocket.setEncryptionEnabled(this@SettingsActivity, checked)
            }
        }
        findViewById<MaterialButton>(R.id.websocket_command_test).setOnClickListener {
            startActivity(Intent(this, com.fuji.xiaoji.diagnostics.WsCommandTestActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.websocket_reconnect).setOnClickListener {
            ServerWebSocket.reconnect(this)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                kotlinx.coroutines.flow.combine(ServerWebSocket.state, ServerWebSocket.loginPhase) { state, _ ->
                    ServerWebSocket.statusText(state)
                }.collect { status ->
                    findViewById<TextView>(R.id.websocket_status).text = status
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VoiceController.state.collect { render(it) }
            }
        }
    }

    private fun refreshHomeUrl() {
        findViewById<TextView>(R.id.home_url_status).text = HomePageSettings.url(this)
            .ifBlank { getString(R.string.home_url_mock) }
    }

    private fun render(state: VoiceController.UiState) {
        val statusText = getString(
            when (state.status) {
                VoiceController.Status.IDLE -> R.string.voice_idle
                VoiceController.Status.NOT_CONFIGURED -> R.string.voice_not_configured
                VoiceController.Status.NO_PERMISSION -> R.string.voice_no_permission
                VoiceController.Status.NO_MIC_ACCESS -> R.string.voice_no_mic_access
                VoiceController.Status.PREPARING -> R.string.voice_preparing
                VoiceController.Status.WAITING_WAKE -> R.string.voice_waiting_wake
                VoiceController.Status.ERROR -> R.string.voice_error
            },
            VoiceController.keywordLabel,
        )
        voiceStatus.text = if (state.error != null) "$statusText\n${state.error}" else statusText
        val wake = state.lastWake
        voiceResult.text = if (wake == null) {
            getString(R.string.voice_wake_none)
        } else {
            getString(
                R.string.voice_wake_last,
                DateFormat.format("HH:mm:ss", wake.atMillis),
                wake.keyword ?: "-",
                wake.score?.toString() ?: "-",
                wake.count,
            )
        } + state.lastQuery?.let { "\n" + getString(R.string.voice_query_last, it) }.orEmpty() +
            state.lastAnswer?.let { "\n" + getString(R.string.voice_answer_last, it) }.orEmpty()
    }

    override fun refresh() {
        if (!::serviceStatus.isInitialized || permissionGateBlocked) return
        val running = KeepAlive.isRunning(this, XiaojiService::class.java)
        serviceStatus.text = getString(if (running) R.string.service_running else R.string.service_stopped)
        toggleService.setText(if (running) R.string.action_stop_service else R.string.action_start_service)
        permissionStatus.text = StartupPermissions.requirements.joinToString("\n") { item ->
            val state = when (PermissionChecklist.state(this, item)) {
                ChecklistState.GRANTED -> "已检测通过"
                ChecklistState.CONFIRMED -> "已手动确认，系统无法核验"
                ChecklistState.DEFERRED -> "已选择稍后设置，系统无法核验"
                ChecklistState.NOT_APPLICABLE -> "无需申请"
                ChecklistState.DENIED -> "未开启"
                ChecklistState.UNKNOWN -> "待手动确认"
            }
            "${item.title}：$state"
        }
    }
}

