package com.fuji.xiaoji.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAnswerCommandTest {
    @Test fun explicitCommands() {
        listOf("接听", "接听电话", "接电话", "帮我接听", "接一下电话", "接听。", "  接听  ", "好的", "可以")
            .forEach { assertTrue(it, PhoneAnswerCommand.matches(it)) }
    }

    @Test fun rejectionAndAmbiguousSpeechMustNotAnswer() {
        listOf("", "不接听", "不要接听", "别接电话", "拒绝接听", "接听还是不接听", "接听一下吗",
            "帮我拒接", "开个玩笑接听", "不，不接听", "接听别人电话", "接听后挂断")
            .forEach { assertFalse(it, PhoneAnswerCommand.matches(it)) }
    }
}
