package com.fuji.xiaoji.websocket

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** 真实与模拟消息共用分类入口；仅输出白名单字段，不执行指令或回显原始报文。 */
internal object DownlinkDiagnostics {
    private val sequence = AtomicLong()
    private val mutableLatest = MutableStateFlow<JSONObject?>(null)
    val latest = mutableLatest.asStateFlow()

    fun receive(text: String, simulated: Boolean, connectionId: Long): JSONObject {
        val result = inspect(text, simulated, connectionId)
            .put("id", sequence.incrementAndGet()).put("atMillis", System.currentTimeMillis())
        mutableLatest.value = result
        return result
    }

    fun playback(id: Long, outcome: String, executed: Boolean) {
        mutableLatest.update { previous ->
            if (previous?.optLong("id") != id) previous
            else JSONObject(previous.toString()).put("outcome", outcome).put("executed", executed)
        }
    }

    fun inspect(text: String, simulated: Boolean, connectionId: Long): JSONObject {
        val packet = if (text.length <= 32_768) runCatching { JSONObject(text) }.getOrNull() else null
        val data = packet?.optJSONObject("data")
        val type = (data?.opt("type") as? String).orEmpty()
        val command = (data?.opt("cmdType") as? String).orEmpty()
        val code = packet?.opt("code") as? Number
        val outcome = when {
            text.length > 32_768 -> "消息过长，仅记录长度"
            packet == null -> "非 JSON 或未知编码，未处理"
            code == null || code.toDouble() != 0.0 -> "业务状态无效或失败，未处理"
            type != "app" -> "非 app 或未知类型，已忽略"
            command.isBlank() -> "缺少 cmdType，未处理"
            else -> "app 指令已收到，待接入执行"
        }
        return JSONObject().put("source", if (simulated) "本地模拟" else "真实 WS")
            .put("connectionId", connectionId).put("chars", text.length)
            .put("json", packet != null).put("type", type.take(40)).put("cmdType", command.take(80))
            .put("code", code ?: JSONObject.NULL).put("executed", false).put("outcome", outcome)
    }
}
