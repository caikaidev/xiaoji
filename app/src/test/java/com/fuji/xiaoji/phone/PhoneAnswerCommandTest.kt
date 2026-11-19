package com.fuji.xiaoji.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAnswerCommandTest {
    @Test fun acceptsExplicitAnswer() {
        listOf("接听", "接听。", " 接听！", "接听电话", "接电话")
            .forEach { assertTrue(it, PhoneAnswerCommand.matches(it)) }
    }

    @Test fun acceptsCommonSpokenCommands() {
        listOf(
            "我要接听", "要接听", "帮我接下", "接听下", "帮我接一下",
            "帮我接个电话", "请接听电话", "接一下电话", "给我接这个电话",
            "嗯，接听一下吧。", "好的，麻烦帮我接听。",
        ).forEach { assertTrue(it, PhoneAnswerCommand.matches(it)) }
    }

    @Test fun acceptsRecognitionAliasesOnlyAsStandaloneCommands() {
        listOf("鸡听", "借丁。").forEach { assertTrue(it, PhoneAnswerCommand.matches(it)) }
        listOf("帮我鸡听", "不要借丁", "鸡听吗", "借丁？", "界定", "借丁是谁")
            .forEach { assertFalse(it, PhoneAnswerCommand.matches(it)) }
    }

    @Test fun rejectsNegativeAndAmbiguousAnswers() {
        listOf(
            "", "不接听", "不要接听", "拒绝接听", "不要接电话", "先别接",
            "接听还是不接听", "接听之后挂断", "好的", "可以", "好",
            "我在说接听电话", "请勿接听", "接听吗", "接听？", "要不要接听",
            "刚才是不是有人说接听", "张三来电，是否要接听？", "接听，算了别接",
        ).forEach { assertFalse(it, PhoneAnswerCommand.matches(it)) }
    }
}
