package com.fuji.xiaoji.voice

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import org.json.JSONObject

/** 唤醒词文件生成与唤醒结果解析。纯逻辑（org.json 在 JVM 单测里由 json 依赖提供）。 */
object WakeText {

    private val GBK: Charset = Charset.forName("GBK")

    /** 唤醒结果的关键信息：唤醒词与得分（得分越高越确定，用来调门限）。 */
    data class WakeResult(val keyword: String?, val score: Int?, val threshold: Int? = null) {
        /** 仅接受有明确词和分数且达到当前档位的结果；不把空回调当作唤醒。 */
        fun meetsThreshold(applied: Int): Boolean = !keyword.isNullOrBlank() && (score ?: Int.MIN_VALUE) >= applied
    }

    /** 兼容单词配置；多个词以中英文逗号或换行分隔，清理后去重并保持顺序。 */
    fun parseKeywords(value: String): List<String> = value
        .split(',', '，', '\n', '\r')
        .map(::normalize)
        .filter { it.isNotEmpty() }
        .distinct()

    /**
     * 唤醒结果是否来自我们加载的唤醒词。讯飞资源包自带一套 Demo 唤醒词（"你好小迪"），
     * 自定义唤醒词没生效时 SDK 会按它唤醒；结果里没有唤醒词时视为匹配。
     */
    fun matchesKeyword(result: WakeResult, keyword: String): Boolean {
        val words = parseKeywords(keyword)
        if (words.isEmpty()) return false
        val actual = result.keyword ?: return true
        return normalize(actual) in words
    }

    private fun normalize(text: String): String = text.filter { it.isLetter() }

    /**
     * 唤醒词文件（UTF-8）：`唤醒词;nCM:门限;`。讯飞要求文件中不能出现阿拉伯数字（门限值除外），
     * 每个词独占一行；词序与会话门限参数保持一致，以会话参数为准。
     */
    fun buildKeywordFile(keyword: String, threshold: Int): String {
        val words = parseKeywords(keyword)
        require(words.isNotEmpty()) { "唤醒词为空" }
        require(threshold > 0) { "唤醒门限必须大于 0" }
        return words.joinToString("") { "$it;nCM:$threshold;\n" }
    }

    /** 文件索引固定为 0，词索引按生成词表的顺序从 0 开始。 */
    fun buildThresholdParam(keyword: String, threshold: Int): String {
        val words = parseKeywords(keyword)
        require(words.isNotEmpty()) { "唤醒词为空" }
        require(threshold > 0) { "唤醒门限必须大于 0" }
        return words.indices.joinToString("|") { "0 $it:$threshold" }
    }

    /** 讯飞结果可能是 UTF-8 也可能是 GBK：先按严格 UTF-8 解，失败再按 GBK。 */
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

    /** 解析唤醒结果 JSON（字段 keyword / ncm，可能包在 rlt 数组里），不是 JSON 或缺字段时对应项为 null。 */
    fun parseWake(raw: String): WakeResult {
        val text = raw.trim()
        if (!text.startsWith("{")) return WakeResult(null, null)
        return runCatching {
            val root = JSONObject(text)
            // 结果可能直接是对象，也可能包在 rlt 数组里
            val json = root.optJSONArray("rlt")?.optJSONObject(0) ?: root
            WakeResult(
                keyword = json.optString("keyword").takeIf { it.isNotEmpty() },
                score = if (json.has("ncm")) json.optInt("ncm") else null,
                threshold = if (json.has("ncmThresh")) json.optInt("ncmThresh") else null,
            )
        }.getOrDefault(WakeResult(null, null))
    }
}

