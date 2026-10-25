package com.fuji.xiaoji.diagnostics

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.R
import com.fuji.xiaoji.assistant.Assistant
import com.fuji.xiaoji.assistant.CommandCatalog
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.web.WebActivity
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 只读取语音状态，绝不启停服务；配置摘要和指令调试从首页迁移到这里。 */
class DiagnosticsActivity : AppCompatActivity() {
    private lateinit var input: EditText
    private lateinit var result: TextView
    private lateinit var send: MaterialButton
    private lateinit var status: TextView
    private val actions = Handler(Looper.getMainLooper())
    private var request = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostics)
        findViewById<MaterialButton>(R.id.diagnostics_back).setOnClickListener { finish() }
        findViewById<TextView>(R.id.voice_debug).text =
            VoiceController.debugInfo + "\n" + Assistant.config.debugSummary()
        input = findViewById(R.id.assistant_input)
        result = findViewById(R.id.assistant_result)
        send = findViewById(R.id.assistant_send)
        status = findViewById(R.id.diagnostics_status)
        send.setOnClickListener { sendQuery() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) sendQuery()
            actionId == EditorInfo.IME_ACTION_SEND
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

    override fun onResume() {
        super.onResume()
        refresh()
        val ready = StartupPermissions.ready(this)
        send.isEnabled = ready
        input.isEnabled = ready
        findViewById<MaterialButton>(R.id.open_web_test).isEnabled = ready
    }

    private fun refresh() {
        val events = VoiceDiagnostics.journal.snapshot().lineSequence().takeLastLines(30)
        status.text = DiagnosticsExporter.statusSnapshot() + "\n\n" +
            events.ifBlank { getString(R.string.diagnostics_empty) }
    }

    /** 仍通过原 Assistant 执行；离开诊断页后取消待执行动作，避免返回首页后突然拨号。 */
    private fun sendQuery() {
        if (!StartupPermissions.ready(this)) return
        val text = input.text.toString().trim()
        if (text.isEmpty() || !send.isEnabled) return
        val token = ++request
        send.isEnabled = false
        result.text = getString(R.string.assistant_thinking)
        Assistant.onQuery(text) { answer ->
            runOnUiThread {
                if (isDestroyed || isFinishing || token != request) return@runOnUiThread
                result.text = answer.text
                val action = answer.action
                if (action == null) {
                    send.isEnabled = true
                } else {
                    actions.postDelayed({
                        if (token == request && !isFinishing && !isDestroyed && StartupPermissions.ready(this)) {
                            runCatching { action.run() }.onFailure {
                                result.setText(R.string.diagnostics_action_failed)
                            }
                            send.isEnabled = true
                        }
                    }, answer.actionDelayMs)
                }
            }
        }
    }

    override fun onStop() {
        ++request
        actions.removeCallbacksAndMessages(null)
        send.isEnabled = true
        super.onStop()
    }

    private fun Sequence<String>.takeLastLines(count: Int): String = toList().takeLast(count).joinToString("\n")
}

