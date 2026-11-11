package com.fuji.xiaoji.websocket

import org.json.JSONObject

/** 只接受已确认的 app 播报协议，其余指令留给后续接入。 */
internal object AppTtsCommand {
    fun content(text: String, equipCode: String): String? {
        if (text.length > 32_768) return null
        val packet = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if ((packet.opt("code") as? Number)?.toDouble() != 0.0) return null
        val data = packet.optJSONObject("data") ?: return null
        if (data.opt("type") != "app" || data.opt("cmdType") != "tts") return null
        // 设备号必须与当前登录及 WS 连接一致，避免播报错投的消息。
        if (equipCode.isBlank() || data.opt("equipCode") != equipCode) return null
        val content = (data.opt("content") as? String)?.trim() ?: return null
        return content.takeIf { it.isNotEmpty() && it.length <= 1_000 }
    }
}
