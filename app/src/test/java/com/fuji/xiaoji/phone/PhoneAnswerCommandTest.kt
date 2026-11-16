package com.fuji.xiaoji.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAnswerCommandTest {
    @Test fun acceptsExplicitAnswer() {
        listOf("接听", "接听。", " 接听！", "接听电话", "接电话")
            .forEach { assertTrue(it, PhoneAnswerCommand.matches(it)) }
    }

    @Test fun rejectsNegativeAndAmbiguousAnswers() {
        listOf("", "不接听", "不要接听", "拒绝接听", "不要接电话",
            "接听还是不接听", "接听之后挂断", "好的", "可以", "好",
            "我在说接听电话", "请勿接听")
            .forEach { assertFalse(it, PhoneAnswerCommand.matches(it)) }
    }
}
