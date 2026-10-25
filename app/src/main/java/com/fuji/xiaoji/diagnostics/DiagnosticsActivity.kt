package com.fuji.xiaoji.diagnostics

import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.R
import com.fuji.xiaoji.assistant.Assistant
import com.fuji.xiaoji.assistant.CommandCatalog
import com.fuji.xiaoji.assistant.Command
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.fuji.xiaoji.websocket.VoiceServerClient
import com.fuji.xiaoji.websocket.VoiceServerProtocol
import com.fuji.xiaoji.websocket.VoiceServerException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
    private var wsTest: Job? = null
    private var observedRevision = ServerWebSocket.revision.value
    private val wsClient = VoiceServerClient(ServerWebSocket.state, ServerWebSocket.messages,
        ServerWebSocket.revision, { text, id -> ServerWebSocket.send(text, id) })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostics)
        findViewById<MaterialButton>(R.id.diagnostics_back).setOnClickListener { finish() }
        input = findViewById(R.id.assistant_input)
        result = findViewById(R.id.assistant_result)
        send = findViewById(R.id.assistant_send)
        status = findViewById(R.id.diagnostics_status)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { ServerWebSocket.state.collect { refresh() } }
                launch {
                    ServerWebSocket.revision.collect { revision ->
                        if (observedRevision != revision) {
                            observedRevision = revision
                            cancelTest()
                            result.text = "连接配置已变更，请重新测试"
                        }
                        refresh()
                    }
                }
                while (isActive) { refresh(); delay(1_000) }
            }
        }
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
        val config = ServerWebSocket.configuration(this)
        val useWs = config.url.isNotBlank()
        findViewById<TextView>(R.id.voice_debug).text = VoiceController.debugInfo + "\n" +
            if (useWs) {
                "当前通道：WebSocket\n" + ServerWebSocket.statusText() +
                    "\n模型：由服务端决定（当前协议未上报）\n已配置 WS，失败不会回退 Gemini" +
                    if (!config.enabled) "\n连接开关已关闭" else ""
            } else {
                "当前通道：原有 Gemini 方案（未配置 WS）\n" + Assistant.config.debugSummary()
            }
        findViewById<TextView>(R.id.assistant_test_title).text = if (useWs)
            "WS 通道测试（发送文本，仅预览回复和动作）" else "Gemini 指令调试（会执行返回的动作）"
        send.text = if (useWs) "测试 WebSocket" else "发送指令（Gemini）"
        val events = VoiceDiagnostics.journal.snapshot().lineSequence().takeLastLines(30)
        status.text = DiagnosticsExporter.statusSnapshot() + "\n\n" +
            events.ifBlank { getString(R.string.diagnostics_empty) }
    }

    /** 按当前地址配置选路；WS 测试复用语音协议与请求客户端，但不执行返回动作。 */
    private fun sendQuery() {
        if (!StartupPermissions.ready(this)) return
        val text = input.text.toString().trim()
        if (text.isEmpty() || !send.isEnabled) return
        val token = ++request
        send.isEnabled = false
        result.text = getString(R.string.assistant_thinking)
        if (ServerWebSocket.configuration(this).url.isNotBlank()) {
            testWebSocket(text, token)
            return
        }
        val configRevision = ServerWebSocket.revision.value
        Assistant.onQuery(text) { answer ->
            runOnUiThread {
                if (isDestroyed || isFinishing || token != request || configRevision != ServerWebSocket.revision.value) return@runOnUiThread
                result.text = answer.text
                val action = answer.action
                if (action == null) {
                    send.isEnabled = true
                } else {
                    actions.postDelayed({
                        if (token == request && configRevision == ServerWebSocket.revision.value && answer.isValid() &&
                            !isFinishing && !isDestroyed && StartupPermissions.ready(this)) {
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

    private fun testWebSocket(text: String, token: Int) {
        val revision = ServerWebSocket.revision.value
        val started = SystemClock.elapsedRealtime()
        wsTest = lifecycleScope.launch {
            try {
                val config = ServerWebSocket.configuration(this@DiagnosticsActivity)
                if (!config.enabled) throw VoiceServerException("WS 连接开关已关闭，请先在设置中启用")
                val reply = wsClient.request(text, revision)
                if (token != request) return@launch
                if (!wsClient.isCurrent(reply)) throw VoiceServerException("连接已变化，请重新测试")
                val description = when (val decision = reply.decision) {
                    is VoiceServerProtocol.Decision.Camera ->
                        "动作：${if (decision.mode == null) "camera.close" else "camera.open / ${decision.mode}"}\n回复：${decision.say}"
                    is VoiceServerProtocol.Decision.Builtin -> {
                        val action = when (val command = decision.command) {
                            is Command.Call -> "call"
                            is Command.OpenWeb -> "open_web / ${command.page.name}"
                            is Command.LaunchApp -> "launch_app / ${command.app.name}"
                            is Command.Reply -> "reply"
                        }
                        "动作：$action\n回复：${decision.command.say}"
                    }
                }
                result.text = "WS 请求成功 · ${SystemClock.elapsedRealtime() - started} ms\n$description\n仅预览，未执行动作；模型由服务端决定"
            } catch (e: CancellationException) {
                throw e
            } catch (e: VoiceServerException) {
                if (token == request) result.text = "WS 测试失败：${e.userMessage}"
            } catch (_: Exception) {
                if (token == request) result.text = "WS 测试失败，请检查连接与服务端配置"
            } finally {
                if (token == request) send.isEnabled = StartupPermissions.ready(this@DiagnosticsActivity)
            }
        }
    }

    private fun cancelTest() {
        ++request
        wsTest?.cancel()
        wsTest = null
        actions.removeCallbacksAndMessages(null)
        send.isEnabled = StartupPermissions.ready(this)
    }

    override fun onStop() {
        if (!send.isEnabled) result.text = "已离开诊断页，本轮测试已取消"
        cancelTest()
        super.onStop()
    }

    private fun Sequence<String>.takeLastLines(count: Int): String = toList().takeLast(count).joinToString("\n")
}

