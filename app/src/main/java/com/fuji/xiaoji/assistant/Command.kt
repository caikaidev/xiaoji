package com.fuji.xiaoji.assistant

import org.json.JSONException
import org.json.JSONObject

/**
 * 大模型把一句话解析成的指令。[say] 是要展示 / 播报给用户的一句话（如"正在呼叫张三"）。
 *
 * 大模型只给"名字"，不给包名和网址：App 和网页都必须在 [CommandCatalog] 白名单里，由 App 映射到真实目标，
 * 模型乱编的名字一律降级为 [Reply]。
 */
sealed class Command {
    abstract val say: String

    /** 打电话：[number] 有值时直接用；否则按 [contact] 在本机通讯录里查号码。 */
    data class Call(val contact: String, val number: String, override val say: String) : Command()

    data class OpenWeb(val page: CommandCatalog.WebPage, override val say: String) : Command()

    data class LaunchApp(val app: CommandCatalog.App, override val say: String) : Command()

    /** 只回复一句话：闲聊、听不懂、不支持的功能。 */
    data class Reply(override val say: String) : Command()

    companion object {
        const val ACTION_CALL = "call"
        const val ACTION_OPEN_WEB = "open_web"
        const val ACTION_LAUNCH_APP = "launch_app"
        const val ACTION_REPLY = "reply"

        /**
         * 解析大模型返回的 JSON（格式见 docs/voice-websocket-protocol.md），并按白名单校验。
         * 格式错误、动作未知、目标不在白名单时都降级为 [Reply]，不抛异常。
         */
        fun parse(json: String, catalog: CommandCatalog): Command {
            val obj = try {
                JSONObject(stripCodeFence(json))
            } catch (e: JSONException) {
                return Reply(CANNOT_UNDERSTAND)
            }
            val say = obj.optString("say").trim()
            val target = obj.optString("target").trim()
            return when (obj.optString("action").trim()) {
                ACTION_CALL -> {
                    val number = normalizeNumber(obj.optString("number"))
                    if (target.isEmpty() && number.isEmpty()) {
                        Reply(say.ifEmpty { "要打给谁？" })
                    } else {
                        Call(target, number, say.ifEmpty { "正在呼叫${target.ifEmpty { number }}" })
                    }
                }
                ACTION_OPEN_WEB -> catalog.findWeb(target)
                    ?.let { OpenWeb(it, say.ifEmpty { "正在打开${it.name}" }) }
                    ?: Reply("暂不支持打开${target.ifEmpty { "这个网页" }}")
                ACTION_LAUNCH_APP -> catalog.findApp(target)
                    ?.let { LaunchApp(it, say.ifEmpty { "正在打开${it.name}" }) }
                    ?: Reply("暂不支持打开${target.ifEmpty { "这个应用" }}")
                ACTION_REPLY -> Reply(say.ifEmpty { CANNOT_UNDERSTAND })
                else -> Reply(CANNOT_UNDERSTAND)
            }
        }

        /** 只保留数字和开头的 +，"138 0013 8000" → "13800138000"。 */
        fun normalizeNumber(raw: String): String {
            val trimmed = raw.trim()
            val digits = trimmed.filter { it.isDigit() }
            if (digits.isEmpty()) return ""
            return if (trimmed.startsWith("+")) "+$digits" else digits
        }

        /** 有的模型会把 JSON 包在 ```json 代码块里。 */
        private fun stripCodeFence(text: String): String =
            text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()

        const val CANNOT_UNDERSTAND = "我没听懂，请再说一遍"
    }
}
