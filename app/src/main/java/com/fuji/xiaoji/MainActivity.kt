package com.fuji.xiaoji

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateFormat
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fuji.foundation.permission.BackgroundPermission
import com.fuji.foundation.permission.BackgroundPermissions
import com.fuji.foundation.permission.PermissionGuide
import com.fuji.foundation.permission.PermissionState
import com.fuji.foundation.service.KeepAlive
import com.fuji.foundation.update.UpdateManager
import com.fuji.xiaoji.assistant.Assistant
import com.fuji.xiaoji.assistant.CommandCatalog
import com.fuji.xiaoji.camera.HikCameraActivity
import com.fuji.xiaoji.service.XiaojiService
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.web.WebActivity
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var serviceStatus: TextView
    private lateinit var permissionStatus: TextView
    private lateinit var toggleService: MaterialButton
    private lateinit var voiceStatus: TextView
    private lateinit var voiceResult: TextView
    private lateinit var voiceDebug: TextView
    private lateinit var assistantInput: EditText
    private lateinit var assistantResult: TextView

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            // 重新启动服务，让前台服务带上麦克风类型并开启语音
            KeepAlive.start(this, XiaojiService::class.java)
        } else if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            showMicSettingsDialog()
        }
        refresh()
        // 麦克风之后接着申请电话 / 通讯录
        requestCallIfNeeded()
    }

    /** 打电话指令用；拒绝了也不影响其他功能，打电话会降级为打开拨号盘。 */
    private val callPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        serviceStatus = findViewById(R.id.service_status)
        permissionStatus = findViewById(R.id.permission_status)
        toggleService = findViewById(R.id.toggle_service)
        voiceStatus = findViewById(R.id.voice_status)
        voiceResult = findViewById(R.id.voice_result)
        voiceDebug = findViewById(R.id.voice_debug)
        voiceDebug.text = VoiceController.debugInfo + "\n" + Assistant.config.debugSummary()
        assistantInput = findViewById(R.id.assistant_input)
        assistantResult = findViewById(R.id.assistant_result)
        findViewById<MaterialButton>(R.id.assistant_send).setOnClickListener { sendDebugQuery() }
        assistantInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) sendDebugQuery()
            actionId == EditorInfo.IME_ACTION_SEND
        }
        findViewById<MaterialButton>(R.id.open_web_test).setOnClickListener {
            val page = CommandCatalog.DEFAULT.webPages.first()
            WebActivity.start(this, page.url, page.name)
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
        findViewById<MaterialButton>(R.id.open_camera).setOnClickListener {
            startActivity(Intent(this, HikCameraActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.check_update).setOnClickListener {
            UpdateManager.checkAndPrompt(this, silent = false)
        }
        findViewById<MaterialButton>(R.id.update_settings).setOnClickListener {
            UpdateManager.showUrlSettingsDialog(this)
        }

        if (savedInstanceState == null) {
            // 启动即拉起常驻服务；随后检查后台权限，权限引导结束后再静默检查更新，避免弹窗叠加
            KeepAlive.start(this, XiaojiService::class.java)
            // 后台权限引导结束后再申请麦克风，最后静默检查更新
            PermissionGuide(this) {
                refresh()
                requestMicIfNeeded {
                    // 已有麦克风权限时在这里申请电话权限；刚授权麦克风的在授权回调里申请
                    if (hasMicPermission()) {
                        requestCallIfNeeded { UpdateManager.checkAndPrompt(this) }
                    } else {
                        UpdateManager.checkAndPrompt(this)
                    }
                }
            }.start()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VoiceController.state.collect { render(it) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        // 授权后返回、或服务曾在后台启动拿不到麦克风时，回到前台重新拉起语音
        val status = VoiceController.state.value.status
        if (hasMicPermission() && KeepAlive.isRunning(this, XiaojiService::class.java) &&
            status in setOf(VoiceController.Status.NO_PERMISSION, VoiceController.Status.NO_MIC_ACCESS)
        ) {
            KeepAlive.start(this, XiaojiService::class.java)
        }
    }

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** 缺麦克风权限时先说明用途再申请；已有权限直接执行 [then]。 */
    private fun requestMicIfNeeded(then: () -> Unit = {}) {
        if (hasMicPermission()) {
            then()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.perm_mic_title)
            .setMessage(R.string.perm_mic_message)
            .setPositiveButton(R.string.perm_mic_grant) { _, _ -> micPermission.launch(Manifest.permission.RECORD_AUDIO) }
            .setNegativeButton(R.string.perm_mic_later, null)
            .setOnDismissListener { then() }
            .show()
    }

    private fun missingCallPermissions() = CALL_PERMISSIONS.filter {
        ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
    }

    /** 缺电话 / 通讯录权限时先说明用途再申请；弹框关闭后执行 [then]。 */
    private fun requestCallIfNeeded(then: () -> Unit = {}) {
        val missing = missingCallPermissions()
        if (missing.isEmpty() || isFinishing) {
            then()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.perm_call_title)
            .setMessage(R.string.perm_call_message)
            .setPositiveButton(R.string.perm_mic_grant) { _, _ -> callPermissions.launch(missing.toTypedArray()) }
            .setNegativeButton(R.string.perm_mic_later, null)
            .setOnDismissListener { then() }
            .show()
    }

    /** 调试：不经过语音，直接把文字交给大模型并执行结果。 */
    private fun sendDebugQuery() {
        val text = assistantInput.text.toString().trim()
        if (text.isEmpty()) return
        assistantResult.text = getString(R.string.assistant_thinking)
        Assistant.onQuery(text) { answer ->
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                assistantResult.text = answer.text
                answer.action?.let { assistantResult.postDelayed(it, answer.actionDelayMs) }
            }
        }
    }

    private fun showMicSettingsDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.perm_mic_title)
            .setMessage(R.string.perm_mic_denied)
            .setPositiveButton(R.string.perm_mic_open_settings) { _, _ ->
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                )
            }
            .setNegativeButton(R.string.perm_mic_later, null)
            .show()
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
            }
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

    private fun refresh() {
        val running = KeepAlive.isRunning(this, XiaojiService::class.java)
        serviceStatus.text = getString(if (running) R.string.service_running else R.string.service_stopped)
        toggleService.setText(if (running) R.string.action_stop_service else R.string.action_start_service)
        permissionStatus.text = BackgroundPermissions.checkAll(this).entries.joinToString("\n") { (permission, state) ->
            "${getString(labelOf(permission))}：${getString(labelOf(state))}"
        }
    }

    private fun labelOf(permission: BackgroundPermission) = when (permission) {
        BackgroundPermission.NOTIFICATION -> R.string.perm_notification
        BackgroundPermission.BATTERY_OPTIMIZATION -> R.string.perm_battery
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

    companion object {
        private val CALL_PERMISSIONS = listOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_CONTACTS)
    }
}
