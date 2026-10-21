package com.fuji.xiaoji.voice

import org.json.JSONObject

/**
 * 讯飞语音听写（流式版）结果拼接。开启动态修正（dwa=wpgs）后，每条结果带序号 sn：
 * - pgs = "apd"：追加一段；
 * - pgs = "rpl"：用本条替换 rg = [起, 止] 范围内的旧结果。
 * 纯逻辑，便于单测。
 */
class IatResult {

    private val segments = sortedMapOf<Int, String>()

    /** 当前拼好的整句。 */
    val text: String get() = segments.values.joinToString("")

    /**
     * 处理一条服务端返回的 `data.result` JSON，返回拼接后的整句。
     * 结构：`{"sn":1,"ls":false,"pgs":"apd","rg":[1,1],"ws":[{"cw":[{"w":"你好"}]}]}`
     */
    fun accept(result: JSONObject): String {
        val sn = result.optInt("sn", segments.size + 1)
        if (result.optString("pgs") == "rpl") {
            val rg = result.optJSONArray("rg")
            if (rg != null && rg.length() == 2) {
                for (i in rg.optInt(0)..rg.optInt(1)) segments.remove(i)
            }
        }
        segments[sn] = words(result)
        return text
    }

    private fun words(result: JSONObject): String = buildString {
        val ws = result.optJSONArray("ws") ?: return@buildString
        for (i in 0 until ws.length()) {
            // 每个词位取第一个候选
            append(ws.optJSONObject(i)?.optJSONArray("cw")?.optJSONObject(0)?.optString("w").orEmpty())
        }
    }
}
