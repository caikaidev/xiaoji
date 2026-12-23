package com.fuji.xiaoji.websocket

import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.camera.CameraMode
import com.fuji.xiaoji.camera.CameraPositionMapping
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest

/** 业务指令的纯校验层；不把未知字段猜成已支持的动作。 */
internal object AppCommandProtocol {
    data class Command(
        val id: String,
        val requestId: String?,
        val type: String,
        val value: String,
        val operation: String = "",
        val deduplicate: Boolean = true,
        val missingAppMessage: String? = null,
        val listen: Boolean = false,
        val answer: RemoteAnswer? = null,
    )

    fun parse(text: String, equipCode: String, now: Long): Command {
        require(text.length <= 32_768) { "指令过长" }
        val packet = JSONObject(text)
        require((packet.opt("code") as? Number)?.toDouble() == 0.0) { "业务状态未成功" }
        val data = packet.getJSONObject("data")
        val phoneCommand = data.opt("type") == "phone"
        require(data.opt("type") == "app" || (phoneCommand && BuildConfig.FLAVOR == "driver" &&
            data.opt("cmdType") == "call_action")) { "非 app 指令" }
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
        if (phoneCommand) {
            require(data.opt("action") == "answer") { "不支持的来电操作" }
            val timestamp = (data.opt("timestamp") as? Number)?.toLong()
                ?: throw IllegalArgumentException("接听指令缺少时间戳")
            val answer = RemoteAnswer(field("phone", 32), timestamp)
            return Command("answer:" + field("callId"), null, "call_action", "", answer = answer)
        }
        val id = if (data.has("messageId")) field("messageId") else
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        val requestId = if (data.has("requestId")) field("requestId") else null
        val type = field("cmdType", 32)
        var operation = ""
        val value = when (type) {
            "tts" -> field("content", 1000)
            "call_up" -> field("phone", 32).also {
                require(it.matches(Regex("\\+?[0-9 ()-]+")) && it.count(Char::isDigit) in 3..20) { "电话号码无效" }
            }
            "operate_camera" -> {
                operation = field("operateType", 8)
                require(operation in setOf("open", "close")) { "摄像头操作无效" }
                if (operation == "close") "all" else field("camera", 16).also {
                    require(it in CameraPositionMapping.positions || CameraMode.fromWire(it) != null) { "摄像头方位无效" }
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
        val missingAppMessage = if (type == "open_app") {
            (data.opt("message") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        } else null
        val listen = if (type == "tts") {
            when (val raw = data.opt("listen")) {
                is Boolean -> raw
                is String -> raw.equals("true", ignoreCase = true)
                else -> false
            }
        } else false
        return Command(id, requestId, type, value, operation, data.has("messageId"), missingAppMessage, listen)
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

/** 仅匹配本次响铃。允许国内号码携带 +86 前缀，不做尾号匹配。 */
internal class RemoteAnswer(private val phone: String, private val timestamp: Long) {
    fun matches(current: String?, ringingSince: Long, now: Long): Boolean {
        if (ringingSince <= 0 || timestamp < ringingSince || timestamp !in (now - 15_000)..(now + 3_000)) return false
        val expected = normalize(phone) ?: return false
        return expected == normalize(current)
    }

    private fun normalize(number: String?): String? {
        val value = number?.filterNot { it in " ()-" } ?: return null
        if (!value.matches(Regex("[+]?[0-9]{3,20}"))) return null
        return if (value.matches(Regex("[+]861[0-9]{10}"))) value.drop(3) else value
    }
}
