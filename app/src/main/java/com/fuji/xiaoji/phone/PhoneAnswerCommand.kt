package com.fuji.xiaoji.phone

/** 只接受明确的接听短指令，不能匹配“不接听”或含糊的“好的”。 */
object PhoneAnswerCommand {
    private val commands = setOf("接听", "接听电话", "接电话")

    fun matches(text: String): Boolean =
        text.replace(Regex("[\\s，。！？、,.!?]"), "") in commands
}
