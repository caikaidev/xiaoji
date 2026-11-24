package com.fuji.xiaoji.settings

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fuji.foundation.service.KeepAlive
import com.fuji.foundation.websocket.WebSocketConfig
import com.fuji.xiaoji.AppHostActivity
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.R
import com.fuji.xiaoji.diagnostics.WsCommandTestActivity
import com.fuji.xiaoji.service.XiaojiService
import com.fuji.xiaoji.websocket.ServerPacketCodec
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.fuji.xiaoji.websocket.ServerEndpointSettings
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import timber.log.Timber

/** 连接配置保存后即时生效；业务报文加密沿用独立即时开关。 */
class ConnectionSettingsActivity : AppHostActivity() {
    private lateinit var httpUrl: TextInputEditText
    private lateinit var httpLayout: TextInputLayout
    private lateinit var url: TextInputEditText
    private lateinit var urlLayout: TextInputLayout
    private lateinit var enabled: SwitchMaterial
    private lateinit var allowInsecure: SwitchMaterial

    override fun onResume() {
        super.onResume()
        DebugSettingsAccess.allowPage(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!DebugSettingsAccess.allowPage(this)) return
        if (permissionGateBlocked) return
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        showSettingsPage(R.string.settings_connection_title, R.layout.settings_connection)
        httpUrl = findViewById(R.id.settings_http_url)
        httpLayout = findViewById(R.id.settings_http_url_layout)
        url = findViewById(R.id.settings_connection_url)
        urlLayout = findViewById(R.id.settings_connection_url_layout)
        enabled = findViewById(R.id.settings_connection_enabled)
        allowInsecure = findViewById(R.id.settings_connection_allow_insecure)
        if (savedInstanceState == null) {
            httpUrl.setText(ServerEndpointSettings.httpUrl(this))
            val config = ServerWebSocket.configuration(this)
            url.setText(config.url)
            enabled.isChecked = config.enabled
            allowInsecure.isChecked = config.allowInsecure
        }

        findViewById<MaterialButton>(R.id.settings_connection_save).setOnClickListener { saveConfiguration() }
        findViewById<SwitchMaterial>(R.id.settings_connection_encryption).apply {
            // 此开关即时持久化，恢复时以真实配置为准，不回放旧的控件状态。
            isSaveEnabled = false
            isChecked = ServerWebSocket.encryptionEnabled(this@ConnectionSettingsActivity)
            setOnCheckedChangeListener { button, checked ->
                if (checked && !ServerPacketCodec.hasSm4Key()) {
                    button.isChecked = false
                    Toast.makeText(this@ConnectionSettingsActivity, R.string.settings_debug_sm4_key_missing,
                        Toast.LENGTH_LONG).show()
                } else {
                    ServerWebSocket.setEncryptionEnabled(this@ConnectionSettingsActivity, checked)
                }
            }
        }
        findViewById<MaterialButton>(R.id.settings_connection_reconnect).setOnClickListener {
            when {
                hasUnsavedChanges() -> Toast.makeText(this,
                    R.string.settings_connection_save_before_reconnect, Toast.LENGTH_SHORT).show()
                !KeepAlive.isRunning(this, XiaojiService::class.java) -> Toast.makeText(this,
                    R.string.settings_connection_start_service, Toast.LENGTH_SHORT).show()
                else -> ServerWebSocket.reconnect(this)
            }
        }
        findViewById<MaterialButton>(R.id.settings_connection_test).setOnClickListener {
            if (hasUnsavedChanges()) {
                Toast.makeText(this, R.string.settings_connection_save_before_test, Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(this, WsCommandTestActivity::class.java))
            }
        }
        val status = findViewById<TextView>(R.id.settings_connection_status)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(ServerWebSocket.state, ServerWebSocket.deviceTokenStatus) { state, phase ->
                    getString(R.string.settings_connection_status_format, ServerWebSocket.statusText(state), phase)
                }.collect { status.text = it }
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!hasUnsavedChanges()) {
                    finish()
                } else {
                    MaterialAlertDialogBuilder(this@ConnectionSettingsActivity)
                        .setTitle(R.string.settings_connection_unsaved_title)
                        .setMessage(R.string.settings_connection_unsaved_message)
                        .setNegativeButton(R.string.settings_connection_keep_editing, null)
                        .setPositiveButton(R.string.settings_connection_discard) { _, _ -> finish() }
                        .show()
                }
            }
        })
    }

    private fun hasUnsavedChanges(): Boolean {
        val saved = ServerWebSocket.configuration(this)
        return httpUrl.text?.toString().orEmpty() != ServerEndpointSettings.httpUrl(this) ||
            url.text?.toString().orEmpty() != saved.url ||
            enabled.isChecked != saved.enabled || allowInsecure.isChecked != saved.allowInsecure
    }

    private fun saveConfiguration() {
        val rawUrl = url.text?.toString().orEmpty()
        val cleanedUrl = WebSocketConfig.cleanUrlInput(rawUrl)
        if (cleanedUrl != rawUrl) url.setText(cleanedUrl)
        val updated = WebSocketConfig(cleanedUrl, enabled.isChecked, allowInsecure.isChecked)
        val error = updated.validationError()
        Timber.tag("WsDiag").i(
            "url_save build=%s before={%s} after={%s} valid=%s",
            BuildConfig.BUILD_ID, WebSocketConfig.inputDiagnostics(rawUrl),
            WebSocketConfig.inputDiagnostics(cleanedUrl), error == null,
        )
        urlLayout.error = error
        if (error != null) {
            url.requestFocus()
            return
        }
        val http = httpUrl.text?.toString().orEmpty().trim()
        val httpError = ServerEndpointSettings.validateHttp(http)
        httpLayout.error = httpError
        if (httpError != null) { httpUrl.requestFocus(); return }
        try {
            ServerEndpointSettings.saveHttpUrl(this, http)
            ServerWebSocket.save(this, updated)
        } catch (e: Exception) {
            Toast.makeText(this, "保存失败，请检查配置", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, R.string.settings_connection_saved, Toast.LENGTH_SHORT).show()
    }
}
