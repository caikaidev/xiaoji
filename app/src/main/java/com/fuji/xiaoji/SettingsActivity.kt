package com.fuji.xiaoji

import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fuji.foundation.permission.BackgroundPermission
import com.fuji.foundation.permission.BackgroundPermissions
import com.fuji.foundation.permission.PermissionGuide
import com.fuji.foundation.permission.PermissionState
import com.fuji.foundation.service.KeepAlive
import com.fuji.foundation.update.UpdateManager
import com.fuji.xiaoji.diagnostics.DiagnosticsActivity
import com.fuji.xiaoji.camera.CameraMode
import com.fuji.xiaoji.camera.CameraPreviewController
import com.fuji.xiaoji.service.XiaojiService
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.fuji.xiaoji.websocket.WebSocketSettingsDialog
import com.fuji.xiaoji.voice.VoiceController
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
        setContentView(R.layout.activity_settings)
        findViewById<MaterialButton>(R.id.settings_back).setOnClickListener { finish() }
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
                KeepAlive.stop(this, XiaojiService::class.java)
            } else {
                KeepAlive.start(this, XiaojiService::class.java)
            }
            toggleService.postDelayed({ refresh() }, 300)
        }
        findViewById<MaterialButton>(R.id.check_permissions).setOnClickListener {
            PermissionGuide.resetConfirmations(this)
            PermissionGuide(this) {
                refresh()
                requestMicIfNeeded { requestCallIfNeeded() }
            }.start()
        }
        findViewById<MaterialButton>(R.id.background_power_settings).setOnClickListener {
            PermissionGuide.resetConfirmation(this, BackgroundPermission.BACKGROUND_POWER)
            PermissionGuide(
                this,
                listOf(BackgroundPermission.BATTERY_OPTIMIZATION, BackgroundPermission.BACKGROUND_POWER),
            ) { refresh() }.start()
        }
        findViewById<MaterialButton>(R.id.open_camera).setOnClickListener {
            runCatching { CameraPreviewController.open(this, CameraMode.OVERVIEW) }.onFailure {
                android.widget.Toast.makeText(this, "摄像头页面暂不可用，请稍后重试", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.check_update).setOnClickListener {
            UpdateManager.checkAndPrompt(this, silent = false)
        }
        findViewById<MaterialButton>(R.id.update_settings).setOnClickListener {
            UpdateManager.showUrlSettingsDialog(this)
        }

        findViewById<MaterialButton>(R.id.websocket_settings).setOnClickListener {
            WebSocketSettingsDialog.show(this)
        }
        findViewById<MaterialButton>(R.id.websocket_reconnect).setOnClickListener {
            ServerWebSocket.reconnect(this)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ServerWebSocket.state.collect { state ->
                    findViewById<TextView>(R.id.websocket_status).text = ServerWebSocket.statusText(state)
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VoiceController.state.collect { render(it) }
            }
        }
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
        val running = KeepAlive.isRunning(this, XiaojiService::class.java)
        serviceStatus.text = getString(if (running) R.string.service_running else R.string.service_stopped)
        toggleService.setText(if (running) R.string.action_stop_service else R.string.action_start_service)
        permissionStatus.text = BackgroundPermissions.checkAll(this).entries.joinToString("\n") { (permission, state) ->
            val stateText = when {
                state == PermissionState.UNKNOWN && PermissionGuide.isConfirmed(this, permission) ->
                    getString(R.string.perm_state_manually_confirmed)
                permission == BackgroundPermission.BACKGROUND_POWER && state == PermissionState.DENIED ->
                    getString(R.string.perm_state_background_restricted)
                else -> getString(labelOf(state))
            }
            "${getString(labelOf(permission))}：$stateText"
        }
    }

    private fun labelOf(permission: BackgroundPermission) = when (permission) {
        BackgroundPermission.NOTIFICATION -> R.string.perm_notification
        BackgroundPermission.BATTERY_OPTIMIZATION -> R.string.perm_battery
        BackgroundPermission.BACKGROUND_POWER -> R.string.perm_background_power
        BackgroundPermission.AUTO_START -> R.string.perm_autostart
        BackgroundPermission.OVERLAY -> R.string.perm_overlay
        BackgroundPermission.BACKGROUND_POPUP -> R.string.perm_popup
        BackgroundPermission.LOCK_SCREEN -> R.string.perm_lockscreen
    }

    private fun labelOf(state: PermissionState) = when (state) {
        PermissionState.GRANTED -> R.string.perm_state_granted
        PermissionState.DENIED -> R.string.perm_state_denied
        PermissionState.UNKNOWN -> R.string.perm_state_unknown
    }

}


