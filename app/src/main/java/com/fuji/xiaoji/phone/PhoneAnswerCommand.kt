package com.fuji.xiaoji.phone

/** 来电期间只接受明确的短口令；不能用 contains("接听")，否则“不接听”会误触发。 */
object PhoneAnswerCommand {
    private val allowed = setOf(
        "接听", "接听电话", "接电话", "帮我接听", "帮我接听电话", "接一下", "接一下电话", "接起来",
        "好的", "好", "可以", "可以接听", "接吧", "接听吧"
    )

    fun matches(text: String): Boolean {
        val normalized = text.replace(Regex("[\\s，。！？、,.!?]"), "")
        return normalized in allowed
    }
}
