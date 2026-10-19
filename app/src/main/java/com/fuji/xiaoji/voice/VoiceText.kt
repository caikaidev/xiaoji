package com.fuji.xiaoji.voice

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import org.json.JSONObject

/** 讯飞返回结果的解码与文字提取。纯逻辑（org.json 在 JVM 单测里由 json 依赖提供）。 */
object VoiceText {

    private val GBK: Charset = Charset.forName("GBK")

    /** 讯飞中文结果可能是 UTF-8 也可能是 GBK：先按严格 UTF-8 解，失败再按 GBK。 */
    fun decode(bytes: ByteArray): String {
        val trimmed = bytes.takeWhile { it != 0.toByte() }.toByteArray()
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(trimmed))
                .toString()
        } catch (e: CharacterCodingException) {
            String(trimmed, GBK)
        }
    }

    /**
     * 从命令词识别结果中取出句子。
     * - readable：JSON，句子由 `ws[].w` 拼接而成；
     * - plain：整句结果，可能是纯文本，也可能是 JSON。
     * 取不到时返回空串。
     */
    fun extractSentence(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return ""
        if (!text.startsWith("{")) return text
        return runCatching {
            val json = JSONObject(text)
            val ws = json.optJSONArray("ws")
            if (ws != null) {
                buildString {
                    for (i in 0 until ws.length()) {
                        append(ws.optJSONObject(i)?.optString("w").orEmpty())
                    }
                }
            } else {
                json.optString("text", json.optString("w", ""))
            }
        }.getOrDefault("")
    }

    /** 识别置信度（readable 的 sc 字段），取不到返回 null。 */
    fun extractScore(raw: String): Int? {
        val text = raw.trim()
        if (!text.startsWith("{")) return null
        return runCatching { JSONObject(text).optInt("sc", -1).takeIf { it >= 0 } }.getOrNull()
    }
}
