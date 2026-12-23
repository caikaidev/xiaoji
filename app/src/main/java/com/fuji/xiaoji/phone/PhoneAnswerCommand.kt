package com.fuji.xiaoji.phone

/** 来电语音口令判定结果。 */
enum class CallVoiceAction {
    ANSWER,
    REJECT,
}

/** 在最终识别结果内查找接听/拒接口令，先排除常见否定、疑问和转述。 */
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

    private val rejectKeywords = Regex(
        "拒接|拒绝接听|拒绝电话|挂断|挂掉|挂(?:个|这个|这通|一下|下)?电话|帮我挂|把电话挂|挂了(?:吧)?|" +
            "不(?:要|用|想|必|能)?接(?:听|电话|这个|这通|一下|下)?|先别接|别接(?:听|电话)?|请勿接听|勿接"
    )
    private val rejectBlockedContext = Regex(
        """[?？"“”「」]|(?:吗|么)$|是否|是不是|能不能|可不可以|该不该|能否|可否|为什么|为何|怎么|是谁|谁说|要不要|还是|""" +
            "不(?:太想|要|用|想|能|必)?(?:挂断|挂掉|挂电话|挂了|拒接|拒绝)|先别(?:挂|拒)|别(?:再|急|忙)?(?:挂|拒)|" +
            "接听之后|接完(?:再)?挂|先接|" +
            "在说|有人说|你说|他说|她说|说过|提到|转述|复述|(?:拒接|挂断|挂掉|不接听)(?:功能|按钮|权限|是什么意思)"
    )

    fun matches(text: String): Boolean {
        val normalized = text.replace(ignoredPunctuation, "")
        return !blockedContext.containsMatchIn(normalized) && answerKeywords.containsMatchIn(normalized)
    }

    fun matchesReject(text: String): Boolean {
        val normalized = text.replace(ignoredPunctuation, "")
        return !rejectBlockedContext.containsMatchIn(normalized) && rejectKeywords.containsMatchIn(normalized)
    }

    fun resolveAction(text: String): CallVoiceAction? = when {
        matches(text) -> CallVoiceAction.ANSWER
        matchesReject(text) -> CallVoiceAction.REJECT
        else -> null
    }

    internal fun announcement(label: String): String {
        val name = label.trim()
        val normalized = name.replace(ignoredPunctuation, "")
        // 播报和录音同时进行。连可能被分段识别的联系人姓名也不能含接听或拒接口令。
        return if (name.isBlank() || name == "有电话" ||
            answerKeywords.containsMatchIn(normalized) || rejectKeywords.containsMatchIn(normalized)
        ) "有来电。"
        else "${name}来电。"
    }
}
