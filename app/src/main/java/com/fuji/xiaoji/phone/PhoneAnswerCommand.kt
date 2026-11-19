package com.fuji.xiaoji.phone

/** 接听关键词可搭配常见口语成分；整句由这些成分组成时才执行接听。 */
object PhoneAnswerCommand {
    private val ignoredPunctuation = Regex("""[\s，。！、,.!]""")
    private val recognitionAliases = setOf("鸡听", "借丁")
    private val spokenCommand = Regex(
        "(?:嗯+|呃|啊|哦|好的?|行)?" +
            "(?:请|麻烦)?" +
            "(?:帮我|给我|我要|我想|我来|要)?" +
            "(?:接听(?:电话)?|接(?:个|这个|这通|一下|下)?电话|接一下|接下)" +
            "(?:一下|下)?吧?"
    )

    fun matches(text: String): Boolean {
        // 保留问号；误识别词只允许作为独立口令出现。
        val normalized = text.replace(ignoredPunctuation, "")
        return normalized in recognitionAliases || spokenCommand.matches(normalized)
    }
}
