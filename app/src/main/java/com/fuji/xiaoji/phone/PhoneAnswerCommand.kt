package com.fuji.xiaoji.phone

/** 在最终识别结果内查找口令，先排除常见否定、疑问和转述。 */
object PhoneAnswerCommand {
    private val ignoredPunctuation = Regex("""[\s，。！、,.!]""")
    private val answerKeywords = Regex(
        "接听|鸡听|借丁|接(?:个|这个|这通|一下|下)?电话|接一下|接下(?!来|去|一[个通])"
    )
    private val blockedContext = Regex(
        """[?？"“”「」]|(?:吗|么)$|是否|是不是|能不能|可不可以|该不该|能否|可否|为什么|为何|怎么|是谁|谁说|""" +
            "不(?:太想|要|用|想|愿意|希望|必|能|准|接|鸡听|借丁)|先别|别(?:再|急|忙|帮|给|现在|接|鸡听|借丁)|" +
            "没必要|无需|拒绝|请勿|勿接|算了|挂断|挂掉|" +
            "在说|有人说|你说|他说|她说|说过|提到|转述|复述|(?:接听|鸡听|借丁)(?:功能|按钮|权限|是什么意思)"
    )

    fun matches(text: String): Boolean {
        val normalized = text.replace(ignoredPunctuation, "")
        return !blockedContext.containsMatchIn(normalized) && answerKeywords.containsMatchIn(normalized)
    }

    internal fun announcement(label: String): String {
        val name = label.trim()
        // 播报和录音同时进行。连可能被分段识别的联系人姓名也不能含接听口令。
        return if (name.isBlank() || name == "有电话" ||
            answerKeywords.containsMatchIn(name.replace(ignoredPunctuation, ""))) "有来电。"
        else "${name}来电。"
    }
}
