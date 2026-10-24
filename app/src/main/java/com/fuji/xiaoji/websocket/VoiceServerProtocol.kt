package com.fuji.xiaoji.websocket

import com.fuji.xiaoji.assistant.Command
import com.fuji.xiaoji.assistant.CommandCatalog
import com.fuji.xiaoji.camera.CameraMode
import org.json.JSONObject

class VoiceServerException(val userMessage: String) : Exception(userMessage)

/** 第一版只发送讯飞最终听写文本，接收单个最终决策；不接受任意 URL、包名或脚本。 */
object VoiceServerProtocol {
    sealed class Decision {
        data class Builtin(val command: Command) : Decision()
        data class Camera(val mode: CameraMode?, val say: String) : Decision()
    }

    fun request(id: String, text: String, timestamp: Long): String {
        if (text.isBlank() || text.length > 4_000) throw VoiceServerException("识别内容为空或过长，请重新说一次")
        return JSONObject().put("version", 1).put("type", "voice.request")
            .put("requestId", id).put("timestamp", timestamp)
            .put("payload", JSONObject().put("text", text).put("inputType", "text")
                .put("source", "iflytek.iat").put("locale", "zh-CN")).toString()
    }

    /** 无关消息忽略；本轮匹配响应格式错误则明确失败，不能误执行部分字段。 */
    fun response(text: String, requestId: String): Decision? {
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (obj.opt("requestId") != requestId || obj.opt("type") != "voice.response") return null
        fun invalid(): Nothing = throw VoiceServerException("服务器响应格式不正确，请稍后重试")
        if (text.toByteArray(Charsets.UTF_8).size > 32 * 1024 || obj.opt("version") != 1) invalid()
        if (obj.has("error")) {
            if (obj.has("result") || obj.optJSONObject("error") == null) invalid()
            throw VoiceServerException("服务器暂时无法处理，请稍后重试")
        }
        val result = obj.optJSONObject("result") ?: invalid()
        fun field(name: String, max: Int, required: Boolean = false): String {
            val value = result.opt(name)
            if (value == null && !required) return ""
            val string = value as? String ?: invalid()
            if (string.length > max || (required && string.isBlank())) invalid()
            return string.trim()
        }
        val action = field("action", 32, true)
        val say = field("say", 1_000)
        val target = field("target", 100)
        val number = field("number", 32)
        when (action) {
            "camera.open" -> {
                val mode = CameraMode.entries.firstOrNull { it.name.lowercase() == field("mode", 16, true) } ?: invalid()
                return Decision.Camera(mode, say.ifBlank { "正在打开摄像头" })
            }
            "camera.close" -> return Decision.Camera(null, say.ifBlank { "正在关闭摄像头" })
            Command.ACTION_REPLY -> if (say.isBlank()) invalid()
            Command.ACTION_CALL -> {
                if (target.isBlank() && number.isBlank()) invalid()
                if (number.isNotEmpty() && (!number.matches(Regex("\\+?[0-9 ()-]+")) ||
                        Command.normalizeNumber(number).count { it.isDigit() } !in 3..20)) invalid()
            }
            Command.ACTION_OPEN_WEB, Command.ACTION_LAUNCH_APP -> if (target.isBlank()) invalid()
            else -> invalid()
        }
        return Decision.Builtin(Command.parse(JSONObject().put("action", action).put("say", say)
            .put("target", target).put("number", number).toString(), CommandCatalog.DEFAULT))
    }
}
