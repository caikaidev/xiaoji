package com.fuji.xiaoji.diagnostics

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.settings.DebugSettingsAccess
import com.fuji.xiaoji.phone.CellularCallDiagnostics
import com.fuji.xiaoji.phone.CellularCallSettings
import com.google.android.material.switchmaterial.SwitchMaterial
import com.fuji.xiaoji.R
import com.fuji.xiaoji.assistant.CommandCatalog
import com.fuji.xiaoji.settings.showSettingsPage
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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!DebugSettingsAccess.allowPage(this)) return
        showSettingsPage(R.string.diagnostics_page_title, R.layout.activity_diagnostics)
        status = findViewById(R.id.diagnostics_status)
        findViewById<SwitchMaterial>(R.id.diagnostics_call_auto_voice).apply {
            isChecked = CellularCallSettings.autoVoiceAnswer(this@DiagnosticsActivity)
            setOnCheckedChangeListener { _, enabled ->
                CellularCallSettings.setAutoVoiceAnswer(this@DiagnosticsActivity, enabled)
                refresh()
            }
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
        findViewById<MaterialButton>(R.id.diagnostics_command_test).setOnClickListener {
            startActivity(Intent(this, WsCommandTestActivity::class.java))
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

    override fun onResume() {
        super.onResume()
        if (!DebugSettingsAccess.allowPage(this)) return
        refresh()
        val ready = StartupPermissions.ready(this)
        findViewById<MaterialButton>(R.id.open_web_test).isEnabled = ready
        findViewById<MaterialButton>(R.id.diagnostics_command_test).isEnabled = ready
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
        status.text = CellularCallDiagnostics.snapshot(this) + "\n\n" +
            DiagnosticsExporter.statusSnapshot() + "\n\n" +
            events.ifBlank { getString(R.string.diagnostics_empty) }
    }

    private fun Sequence<String>.takeLastLines(count: Int): String = toList().takeLast(count).joinToString("\n")
}



