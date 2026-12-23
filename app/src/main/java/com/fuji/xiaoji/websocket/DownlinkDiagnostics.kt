package com.fuji.xiaoji.websocket

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** 真实与模拟消息共用分类入口；仅输出白名单字段，不执行指令或回显原始报文。 */
internal object DownlinkDiagnostics {
    private val businessFields = listOf(
        "type", "cmdType", "equipCode", "timestamp", "messageId", "requestId",
        "phone", "action", "callId", "content", "operateType", "camera", "package", "message", "url", "status",
    )
    private val sequence = AtomicLong()
    private val mutableLatest = MutableStateFlow<JSONObject?>(null)
    val latest = mutableLatest.asStateFlow()
    private val mutableHistory = MutableStateFlow<List<JSONObject>>(emptyList())
    val history = mutableHistory.asStateFlow()

    fun receive(text: String, simulated: Boolean, connectionId: Long): JSONObject =
        publish(inspect(text, simulated, connectionId))

    /** 解码失败保留真实报文长度与错误原因，不再伪装成收到零字符消息。 */
    fun decodeFailure(wire: String, connectionId: Long, error: Exception, mode: String = "SM4"): JSONObject = publish(
        JSONObject().put("source", "真实 WS").put("connectionId", connectionId)
            .put("chars", wire.length).put("json", false).put("type", "").put("cmdType", "")
            .put("code", JSONObject.NULL).put("executed", false)
            .put("decodeDiagnostic", WsDecodeDiagnostics.describe(wire))
            .put("outcome", "$mode 解码失败：${error.message ?: error.javaClass.simpleName}"),
    )

    private fun publish(result: JSONObject): JSONObject {
        result.put("id", sequence.incrementAndGet()).put("atMillis", System.currentTimeMillis())
        mutableLatest.value = result
        mutableHistory.update { (it + result).takeLast(100) }
        return result
    }

    fun playback(id: Long, outcome: String, executed: Boolean) {
        mutableHistory.update { records -> records.map {
            if (it.optLong("id") == id) JSONObject(it.toString()).put("outcome", outcome).put("executed", executed) else it
        } }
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
            type == "phone" && command == "call_action" -> "收到来电操作，等待校验"
            type != "app" -> "非 app 或未知类型，已忽略"
            command.isBlank() -> "缺少 cmdType，未处理"
            else -> "app 指令已收到，等待校验和执行"
        }
        val result = JSONObject().put("source", if (simulated) "本地模拟" else "真实 WS")
            .put("connectionId", connectionId).put("chars", text.length)
            .put("json", packet != null).put("type", type.take(40)).put("cmdType", command.take(80))
            .put("code", code ?: JSONObject.NULL).put("executed", false).put("outcome", outcome)
        if (data != null && command !in setOf("keep_alived", "command_result")) {
            val fields = JSONObject()
            for (key in businessFields) {
                fields.put(key, when (data.opt(key)) {
                    null -> "missing"
                    JSONObject.NULL -> "null"
                    is String -> "string"
                    is Number -> "number"
                    is Boolean -> "boolean"
                    is JSONObject -> "object"
                    else -> "array"
                })
            }
            result.put("fieldTypes", fields)
            (data.opt("timestamp") as? Number)?.let { result.put("commandTimestamp", it) }
        }
        return result
    }
}
