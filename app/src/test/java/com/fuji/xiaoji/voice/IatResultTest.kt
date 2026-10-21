package com.fuji.xiaoji.voice

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class IatResultTest {

    private fun result(sn: Int, pgs: String, words: List<String>, rg: Pair<Int, Int>? = null): JSONObject {
        val ws = words.joinToString(",") { """{"cw":[{"w":"$it"}]}""" }
        val range = rg?.let { ""","rg":[${it.first},${it.second}]""" }.orEmpty()
        return JSONObject("""{"sn":$sn,"pgs":"$pgs"$range,"ws":[$ws]}""")
    }

    @Test
    fun appendsSegments() {
        val r = IatResult()
        assertEquals("今天", r.accept(result(1, "apd", listOf("今天"))))
        assertEquals("今天天气", r.accept(result(2, "apd", listOf("天气"))))
    }

    @Test
    fun replacesRange() {
        val r = IatResult()
        r.accept(result(1, "apd", listOf("今天")))
        r.accept(result(2, "apd", listOf("天七")))
        // 第 3 条把 1..2 替换成修正后的整句
        assertEquals("今天天气怎么样", r.accept(result(3, "rpl", listOf("今天", "天气", "怎么样"), 1 to 2)))
        assertEquals("今天天气怎么样？", r.accept(result(4, "apd", listOf("？"))))
    }

    @Test
    fun withoutPgs_justAppends() {
        val r = IatResult()
        r.accept(JSONObject("""{"sn":1,"ws":[{"cw":[{"w":"打开"}]},{"cw":[{"w":"导航"}]}]}"""))
        assertEquals("打开导航", r.text)
    }
}
