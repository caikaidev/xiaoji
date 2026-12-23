package com.fuji.xiaoji

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.fuji.foundation.permission.checklist.ChecklistState
import com.fuji.foundation.permission.checklist.PermissionChecklist
import com.fuji.foundation.service.KeepAlive
import com.fuji.xiaoji.camera.PreviewLaunchOrigin
import com.fuji.xiaoji.camera.HikPreviewApp
import com.fuji.xiaoji.camera.HikVehicleInfoProvider
import com.fuji.xiaoji.camera.CameraTestActivity
import com.fuji.xiaoji.diagnostics.DiagnosticsActivity
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.service.XiaojiService
import com.fuji.xiaoji.settings.AboutSettingsActivity
import com.fuji.xiaoji.settings.ConnectionSettingsActivity
import com.fuji.xiaoji.settings.DebugSettingsAccess
import com.fuji.xiaoji.settings.HomeSettingsActivity
import com.fuji.xiaoji.settings.PermissionSettingsActivity
import com.fuji.xiaoji.settings.SettingsAdapter
import com.fuji.xiaoji.settings.SettingsDestination
import com.fuji.xiaoji.settings.SettingsRow
import com.fuji.xiaoji.settings.VoiceSettingsActivity
import com.fuji.xiaoji.settings.showSettingsPage
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.web.HomePageSettings
import com.fuji.xiaoji.websocket.ServerWebSocket
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** H5 与原生入口共用设置首页；具体配置和操作由各子页面负责。 */
open class SettingsActivity : AppHostActivity() {
    protected open val debugSettingsOnly = false
    private val showDebugSettings get() = debugSettingsOnly || !BuildConfig.PRODUCTION
    private var debugUnlockDialog: AlertDialog? = null
    private var openAppTestDialog: AlertDialog? = null
    private var uploadingLogs = false
    private lateinit var settingsAdapter: SettingsAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (permissionGateBlocked) return
        if (debugSettingsOnly && !DebugSettingsAccess.ownsSession(this)) {
            finish()
            return
        }
        val settingsTitle = if (debugSettingsOnly) R.string.settings_debug_title else R.string.settings_title
        showSettingsPage(settingsTitle, R.layout.activity_settings, if (debugSettingsOnly) null else ::unlockDebugSettings)
        settingsAdapter = SettingsAdapter(::open)
        findViewById<RecyclerView>(R.id.settings_list).apply {
            layoutManager = LinearLayoutManager(this@SettingsActivity)
            adapter = settingsAdapter
            itemAnimator = null
        }
        refresh()
        if (showDebugSettings) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    combine(ServerWebSocket.state, ServerWebSocket.deviceTokenStatus, VoiceController.state,
                        HikVehicleInfoProvider.state) { _, _, _, _ ->
                        Unit
                    }.collect { refresh() }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (debugSettingsOnly && !DebugSettingsAccess.ownsSession(this)) finish()
    }

    override fun onDestroy() {
        debugUnlockDialog?.dismiss()
        openAppTestDialog?.dismiss()
        if (debugSettingsOnly && isFinishing) DebugSettingsAccess.lock(this)
        super.onDestroy()
    }

    private fun unlockDebugSettings() {
        if (debugUnlockDialog?.isShowing != true) debugUnlockDialog = DebugSettingsAccess.prompt(this)
    }

    override fun refresh() {
        if (!::settingsAdapter.isInitialized || permissionGateBlocked) return
        settingsAdapter.submitList(buildList {
            if (showDebugSettings) {
                add(SettingsRow.Header(R.string.settings_group_general))
                val running = KeepAlive.isRunning(this@SettingsActivity, XiaojiService::class.java)
                add(SettingsRow.Entry(SettingsDestination.HOME, R.string.settings_entry_home,
                    HomePageSettings.url(this@SettingsActivity).ifBlank { getString(R.string.home_url_mock) },
                    R.drawable.ic_settings_home))
                add(SettingsRow.Entry(SettingsDestination.VOICE, R.string.settings_voice_title,
                    getString(if (running) R.string.settings_voice_running else R.string.settings_voice_stopped),
                    R.drawable.ic_settings_voice))
                add(SettingsRow.Entry(SettingsDestination.CONNECTION, R.string.settings_entry_connection,
                    ServerWebSocket.statusText(), R.drawable.ic_settings_connection))
            }
            if (!debugSettingsOnly) {
                add(SettingsRow.Entry(SettingsDestination.PERMISSIONS, R.string.settings_permissions_title,
                    permissionSummary(), R.drawable.ic_settings_permissions))
            }
            if (showDebugSettings) {
                add(SettingsRow.Header(R.string.settings_group_support))
                add(SettingsRow.Entry(SettingsDestination.VEHICLE_PLATE, R.string.settings_vehicle_plate_title,
                    HikVehicleInfoProvider.state.value.summary(), R.drawable.ic_settings_camera))
                add(SettingsRow.Entry(SettingsDestination.CAMERA_PREVIEW, R.string.settings_camera_preview_title,
                    getString(R.string.settings_camera_preview_summary), R.drawable.ic_settings_camera))
                add(SettingsRow.Entry(SettingsDestination.CAMERA, R.string.settings_camera_title,
                    getString(R.string.settings_camera_summary), R.drawable.ic_settings_camera))
                add(SettingsRow.Entry(SettingsDestination.DIAGNOSTICS, R.string.settings_diagnostics_title,
                    getString(R.string.settings_diagnostics_summary), R.drawable.ic_settings_diagnostics))
            }
            if (!debugSettingsOnly) {
                add(SettingsRow.Entry(SettingsDestination.OPEN_APP_TEST, R.string.settings_open_app_test_title,
                    getString(R.string.settings_open_app_test_summary), R.drawable.ic_settings_diagnostics))
                add(SettingsRow.Entry(SettingsDestination.UPLOAD_LOGS, R.string.settings_upload_logs,
                    if (uploadingLogs) "正在打包并上传…" else if (BuildConfig.PRODUCTION) "上传当前日志，供售后排查"
                    else "上传当前日志到配置的 HTTP 服务器",
                    R.drawable.ic_settings_diagnostics))
                add(SettingsRow.Entry(SettingsDestination.ABOUT, R.string.settings_about_title,
                    getString(R.string.settings_version_summary, BuildConfig.VERSION_NAME), R.drawable.ic_settings_about))
            }
        })
    }

    private fun uploadLogs() {
        if (uploadingLogs) return
        uploadingLogs = true
        refresh()
        lifecycleScope.launch {
            try {
                com.fuji.xiaoji.diagnostics.ManualLogUpload.upload(applicationContext)
                androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("日志上传成功")
                    .setMessage("服务器已接收本次日志，可按设备编号和上传时间查询。")
                    .setPositiveButton("知道了", null).show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("日志上传失败")
                    .setMessage(if (BuildConfig.PRODUCTION) "请检查网络后重试。"
                        else "请检查 HTTP 服务器地址和网络后重试。错误类型：" + e.javaClass.simpleName)
                    .setPositiveButton("知道了", null).show()
            } finally {
                uploadingLogs = false
                refresh()
            }
        }
    }

    private fun permissionSummary(): String {
        val states = StartupPermissions.requirements.map { PermissionChecklist.state(this, it) }
        val detected = states.count { it == ChecklistState.GRANTED || it == ChecklistState.NOT_APPLICABLE }
        val confirmed = states.count { it == ChecklistState.CONFIRMED }
        val pending = states.size - detected - confirmed
        return getString(R.string.settings_permissions_summary, detected, confirmed, pending)
    }

    private fun open(destination: SettingsDestination) {
        val target = when (destination) {
            SettingsDestination.HOME -> HomeSettingsActivity::class.java
            SettingsDestination.VOICE -> VoiceSettingsActivity::class.java
            SettingsDestination.CONNECTION -> ConnectionSettingsActivity::class.java
            SettingsDestination.PERMISSIONS -> PermissionSettingsActivity::class.java
            SettingsDestination.DIAGNOSTICS -> DiagnosticsActivity::class.java
            SettingsDestination.ABOUT -> AboutSettingsActivity::class.java
            SettingsDestination.UPLOAD_LOGS -> { uploadLogs(); return }
            SettingsDestination.OPEN_APP_TEST -> { openAppTest(); return }
            SettingsDestination.CAMERA -> CameraTestActivity::class.java
            SettingsDestination.CAMERA_PREVIEW -> { openCameraPreview(); return }
            SettingsDestination.VEHICLE_PLATE -> {
                if (showDebugSettings) HikVehicleInfoProvider.refresh(application)
                return
            }
        }
        startActivity(Intent(this, target))
    }

    private fun openAppTest() {
        if (openAppTestDialog?.isShowing == true) return
        val content = layoutInflater.inflate(R.layout.dialog_open_app_test, null)
        content.findViewById<TextView>(R.id.open_app_test_package).text =
            getString(R.string.settings_open_app_test_package, ServerWebSocket.OPEN_APP_TEST_PACKAGE)
        val status = content.findViewById<TextView>(R.id.open_app_test_status)
        val buttons = listOf(
            content.findViewById<Button>(R.id.open_app_test_with_message) to
                getString(R.string.settings_open_app_test_message),
            content.findViewById<Button>(R.id.open_app_test_without_message) to null,
            content.findViewById<Button>(R.id.open_app_test_empty_message) to "",
        )
        fun refreshButtons() {
            val enabled = !ServerWebSocket.openAppTestRunning
            buttons.forEach { (button, _) -> button.isEnabled = enabled }
        }
        buttons.forEach { (button, message) ->
            button.setOnClickListener {
                try {
                    ServerWebSocket.testOpenApp(message)
                } catch (error: Exception) {
                    status.text = getString(R.string.settings_open_app_test_error,
                        error.message ?: error.javaClass.simpleName)
                }
                refreshButtons()
            }
        }
        refreshButtons()
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.settings_open_app_test_title)
            .setView(content)
            .setPositiveButton(R.string.settings_open_app_test_close, null)
            .create()
        openAppTestDialog = dialog
        val observation = lifecycleScope.launch {
            ServerWebSocket.openAppTestState.collect { state ->
                status.text = state.outcome.ifBlank { getString(R.string.settings_open_app_test_idle) }
                refreshButtons()
            }
        }
        dialog.setOnDismissListener {
            observation.cancel()
            openAppTestDialog = null
        }
        dialog.show()
    }

    private fun openCameraPreview() {
        try {
            HikPreviewApp.open(this, PreviewLaunchOrigin.MANUAL, "设置页入口")
        } catch (e: RuntimeException) {
            Toast.makeText(this, R.string.settings_camera_unavailable, Toast.LENGTH_SHORT).show()
        }
    }
}
