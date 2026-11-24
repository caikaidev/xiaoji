package com.fuji.xiaoji.diagnostics

import android.os.Bundle
import android.provider.Settings
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fuji.foundation.update.RequiredUpdate
import com.fuji.foundation.websocket.WebSocketStatus
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.settings.DebugSettingsAccess
import com.fuji.xiaoji.R
import com.fuji.xiaoji.permission.PermissionGuardActivity
import com.fuji.xiaoji.settings.showSettingsPage
import com.fuji.xiaoji.websocket.DownlinkDiagnostics
import com.fuji.xiaoji.websocket.ServerEndpointSettings
import com.fuji.xiaoji.websocket.ServerSttClient
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** HTTP 触发服务端真实下发，观察常驻 WS，不创建额外连接或绕过指令校验。 */
class WsCommandTestActivity : PermissionGuardActivity() {
    private val client = ServerSttClient()
    private var sending = false
    private var afterId = 0L
    private lateinit var send: MaterialButton
    private lateinit var result: TextView
    private lateinit var device: String

    override fun onResume() {
        super.onResume()
        DebugSettingsAccess.allowPage(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!DebugSettingsAccess.allowPage(this)) return
        if (permissionGateBlocked) return
        showSettingsPage(R.string.diagnostics_command_test_title, R.layout.activity_ws_command_test)
        device = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        afterId = savedInstanceState?.getLong("afterId") ?: 0L
        send = findViewById(R.id.ws_test_send)
        result = findViewById(R.id.ws_test_result)
        savedInstanceState?.getString("result")?.let { result.text = it }
        findViewById<TextView>(R.id.ws_test_info).text =
            "POST ${ServerEndpointSettings.httpUrl(this).trimEnd('/')}/app-api/app/stt\n设备号：$device\n版本：${BuildConfig.VERSION_NAME}\nHTTP 明文 JSON · WS ${ServerWebSocket.packetModeLabel(this)}"
        send.setOnClickListener { submit() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { ServerWebSocket.state.collect { renderConnection() } }
                launch { ServerWebSocket.deviceTokenStatus.collect { renderConnection() } }
                launch { DownlinkDiagnostics.history.collect { renderMessages() } }
            }
        }
    }

    private fun renderConnection() {
        findViewById<TextView>(R.id.ws_test_connection).text = ServerWebSocket.statusText() +
            "\n设备令牌：${ServerWebSocket.deviceTokenStatus.value}" +
            if (ServerWebSocket.state.value.status != WebSocketStatus.CONNECTED) "\n请先在设置中启动服务并连接 WS。" else ""
        send.isEnabled = !sending && ServerWebSocket.state.value.status == WebSocketStatus.CONNECTED
    }

    private fun submit() {
        if (sending || RequiredUpdate.required.value) return
        if (ServerWebSocket.state.value.status != WebSocketStatus.CONNECTED) { renderConnection(); return }
        val input = findViewById<EditText>(R.id.ws_test_content)
        val text = input.text.toString().trim()
        if (text.isBlank()) { input.error = "请输入指令"; return }
        val type = if (findViewById<RadioGroup>(R.id.ws_test_type).checkedRadioButtonId == R.id.ws_test_h5) "h5" else "app"
        afterId = DownlinkDiagnostics.history.value.maxOfOrNull { it.optLong("id") } ?: 0L
        sending = true
        renderConnection()
        renderMessages()
        result.text = "正在发送（type=$type）…"
        lifecycleScope.launch {
            try {
                val response = client.testCancellable(
                    ServerEndpointSettings.httpUrl(this@WsCommandTestActivity), device, BuildConfig.VERSION_NAME, text, type,
                )
                result.text = "type=$type · HTTP ${response.httpCode} · 业务 code=${response.businessCode ?: "无法解析"} · ${response.elapsedMillis} ms\n" +
                    if (response.successful) "请求已接受，请查看下方执行结果。"
                    else "请求未确认成功，请检查接口响应；不会自动重试。"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                result.text = "请求未完成：${error.javaClass.simpleName}。服务端可能已收到请求，请检查下发记录后再决定是否重试。"
            } finally {
                sending = false
                renderConnection()
            }
        }
    }

    private fun renderMessages() {
        val messages = DownlinkDiagnostics.history.value.filter { it.optLong("id") > afterId && it.optString("source") == "真实 WS" }
        findViewById<TextView>(R.id.ws_test_messages).text = messages.takeLast(30).reversed().joinToString("\n\n") {
            val time = android.text.format.DateFormat.format("HH:mm:ss", it.optLong("atMillis"))
            "$time · ${it.optString("type").ifBlank { "未知类型" }} / ${it.optString("cmdType").ifBlank { "未知指令" }}\n${it.optString("outcome")}"
        }.ifBlank { "暂无下发消息，请确认目标设备和类型。" }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong("afterId", afterId)
        if (::result.isInitialized) outState.putString("result", if (sending)
            "页面已重建，原请求结果未知；不会自动重发，请先检查 WS 记录。" else result.text.toString())
    }
}

