package com.fuji.xiaoji.websocket

import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest

/** 业务指令的纯校验层；不把未知字段猜成已支持的动作。 */
internal object AppCommandProtocol {
    data class Command(val id: String, val requestId: String?, val type: String, val value: String,
        val operation: String = "", val deduplicate: Boolean = true,
        val callSessionId: String = "")

    fun parse(text: String, equipCode: String, now: Long): Command {
        require(text.length <= 32_768) { "指令过长" }
        val packet = JSONObject(text)
        require((packet.opt("code") as? Number)?.toDouble() == 0.0) { "业务状态未成功" }
        val data = packet.getJSONObject("data")
        require(data.opt("type") == "app") { "非 app 指令" }
        require(equipCode.isNotBlank() && data.opt("equipCode") == equipCode) { "设备编号不匹配" }
        fun field(name: String, max: Int = 128): String {
            val value = (data.opt(name) as? String)?.trim()
            require(!value.isNullOrEmpty() && value.length <= max) { "指令参数无效：$name" }
            return value
        }
        if (data.has("timestamp")) {
            val timestamp = (data.opt("timestamp") as? Number)?.toLong()
            require(timestamp != null && timestamp in (now - 120_000)..(now + 30_000)) { "指令已过期或设备时间异常" }
        }
        val id = if (data.has("messageId")) field("messageId") else
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        val requestId = if (data.has("requestId")) field("requestId") else null
        val type = field("cmdType", 32)
        var operation = ""
        val callSessionId = if (type == "call_answer") field("callSessionId", 64).also {
            require(it.matches(Regex("[0-9a-fA-F-]{36}"))) { "来电会话 ID 无效" }
            require(requestId != null && data.has("messageId")) { "接听指令必须包含 requestId 和 messageId" }
        } else ""
        val value = when (type) {
            "call_answer" -> "answer"
            "tts" -> field("content", 1000)
            "call_up" -> field("phone", 32).also {
                require(it.matches(Regex("\\+?[0-9 ()-]+")) && it.count(Char::isDigit) in 3..20) { "电话号码无效" }
            }
            "operate_camera" -> {
                operation = field("operateType", 8)
                require(operation in setOf("open", "close")) { "摄像头操作无效" }
                if (operation == "close") "all" else field("camera", 16).also {
                    require(it in setOf("all", "left", "right", "behind", "ch1", "ch2", "ch3", "ch4")) { "摄像头方位无效" }
                }
            }
            "open_app" -> field("package", 200).also {
                require(it.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))) { "应用包名无效" }
            }
            "open_h5" -> field("url", 2048).also {
                val uri = URI(it)
                require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null) { "网页地址无效" }
            }
            "rec_sound" -> field("status", 1).also { require(it in setOf("0", "1", "2")) { "录音状态无效" } }
            else -> throw IllegalArgumentException("不支持的指令")
        }
        return Command(id, requestId, type, value, operation, data.has("messageId"), callSessionId)
    }
}

/** 有界去重表；连接重建不清空，拒绝重放已经接受的命令。 */
internal class CommandLedger {
    private val entries = linkedMapOf<String, Long>()
    @Synchronized fun claim(id: String, now: Long): Boolean {
        entries.entries.removeAll { now - it.value > 24 * 60 * 60 * 1000L }
        if (entries.containsKey(id)) return false
        if (entries.size >= 512) entries.remove(entries.keys.first())
        entries[id] = now
        return true
    }
}
