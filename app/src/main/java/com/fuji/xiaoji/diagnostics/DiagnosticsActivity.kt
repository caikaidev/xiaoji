package com.fuji.xiaoji.diagnostics

import android.os.Bundle
import android.os.Build
import android.app.role.RoleManager
import androidx.activity.result.contract.ActivityResultContracts
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.phone.CellularCallOverlay
import com.fuji.xiaoji.phone.CellularCallDiagnostics
import com.fuji.xiaoji.phone.CellularCallSettings
import com.google.android.material.switchmaterial.SwitchMaterial
import com.fuji.xiaoji.R
import com.fuji.xiaoji.assistant.CommandCatalog
import com.fuji.xiaoji.websocket.ServerWebSocket
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.web.WebActivity
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 展示运行状态和配置摘要，支持本地日志导出。 */
class DiagnosticsActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var testOverlay: CellularCallOverlay
    private val screeningRoleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refresh()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostics)
        findViewById<MaterialButton>(R.id.diagnostics_back).setOnClickListener { finish() }
        status = findViewById(R.id.diagnostics_status)
        testOverlay = CellularCallOverlay(this)
        findViewById<MaterialButton>(R.id.diagnostics_caller_role).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val roles = getSystemService(RoleManager::class.java)
                if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)) {
                    screeningRoleLauncher.launch(roles.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
                } else Toast.makeText(this, "系统没有提供来电识别角色", Toast.LENGTH_LONG).show()
            } else Toast.makeText(this, "Android 10 以下不支持角色授权", Toast.LENGTH_LONG).show()
        }
        findViewById<SwitchMaterial>(R.id.diagnostics_call_auto_voice).apply {
            isChecked = CellularCallSettings.autoVoiceAnswer(this@DiagnosticsActivity)
            setOnCheckedChangeListener { _, checked ->
                CellularCallSettings.setAutoVoiceAnswer(this@DiagnosticsActivity, checked)
                refresh()
            }
        }
        findViewById<MaterialButton>(R.id.diagnostics_call_overlay_test).setOnClickListener {
            if (!testOverlay.showDemo()) {
                Toast.makeText(this, "请先授权“显示在其他应用上层”", Toast.LENGTH_LONG).show()
            }
            refresh()
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { ServerWebSocket.state.collect { refresh() } }
                while (isActive) { refresh(); delay(1_000) }
            }
        }
        findViewById<MaterialButton>(R.id.open_web_test).setOnClickListener {
            val page = CommandCatalog.DEFAULT.webPages.first()
            WebActivity.start(this, page.url, page.name)
        }
        findViewById<MaterialButton>(R.id.diagnostics_refresh).setOnClickListener { refresh() }
        val export = findViewById<MaterialButton>(R.id.diagnostics_export)
        export.setOnClickListener {
            export.isEnabled = false
            export.setText(R.string.diagnostics_exporting)
            // 固定本次状态快照；文件整理和日志 flush 不阻塞主线程。
            val snapshot = DiagnosticsExporter.statusSnapshot()
            lifecycleScope.launch {
                try {
                    val file = withContext(Dispatchers.IO) {
                        DiagnosticsExporter.collect(applicationContext, snapshot)
                    }
                    if (!isFinishing) DiagnosticsExporter.share(this@DiagnosticsActivity, file)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Toast.makeText(this@DiagnosticsActivity, R.string.diagnostics_export_failed, Toast.LENGTH_LONG).show()
                } finally {
                    export.isEnabled = true
                    export.setText(R.string.diagnostics_export)
                }
            }
        }
    }

    override fun onDestroy() {
        if (::testOverlay.isInitialized) testOverlay.dismiss()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        val ready = StartupPermissions.ready(this)
        findViewById<MaterialButton>(R.id.open_web_test).isEnabled = ready
    }

    private fun refresh() {
        val config = ServerWebSocket.configuration(this)
        findViewById<TextView>(R.id.voice_debug).text = VoiceController.debugInfo + "\n" +
            "当前通道：WebSocket\n" + ServerWebSocket.statusText() +
            "\n模型：由服务端决定（当前协议未上报）" + when {
                config.url.isBlank() -> "\n请先在设置中配置服务器地址"
                !config.enabled -> "\n连接开关已关闭"
                else -> ""
            }
        val events = VoiceDiagnostics.journal.snapshot().lineSequence().takeLastLines(30)
        val screening = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
        } else false
        status.text = "来电识别角色：${if (screening) "已授权" else "未授权"}\n" +
            CellularCallDiagnostics.snapshot(this) + "\n\n" +
            DiagnosticsExporter.statusSnapshot() + "\n\n" +
            events.ifBlank { getString(R.string.diagnostics_empty) }
    }

    private fun Sequence<String>.takeLastLines(count: Int): String = toList().takeLast(count).joinToString("\n")
}


