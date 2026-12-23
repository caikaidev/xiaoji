package com.fuji.xiaoji.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAnswerCommandTest {
    @Test fun incomingAnnouncementOmitsAnswerKeywords() {
        assertEquals("张三来电。", PhoneAnswerCommand.announcement("张三"))
        assertEquals("陌生号码来电。", PhoneAnswerCommand.announcement("陌生号码"))
        assertEquals("有来电。", PhoneAnswerCommand.announcement("有电话"))
        assertEquals("有来电。", PhoneAnswerCommand.announcement("联系人接听"))
        assertEquals("有来电。", PhoneAnswerCommand.announcement("不要借丁"))
        assertEquals("有来电。", PhoneAnswerCommand.announcement("联系人挂断"))
    }

    @Test fun acceptsExplicitAnswer() {
        listOf("接听", "接听。", " 接听！", "接听电话", "接电话")
            .forEach { assertTrue(it, PhoneAnswerCommand.matches(it)) }
    }

    @Test fun acceptsCommonSpokenCommands() {
        listOf(
            "我要接听", "要接听", "帮我接下", "接听下", "帮我接一下",
            "帮我接个电话", "请接听电话", "接一下电话", "给我接这个电话",
            "嗯，接听一下吧。", "好的，麻烦帮我接听。", "我手上有东西，帮忙接听下这个电话",
        ).forEach { assertTrue(it, PhoneAnswerCommand.matches(it)) }
    }

    @Test fun acceptsRecognitionAliasesWithinSpokenCommands() {
        listOf("鸡听", "借丁。", "帮我鸡听", "嗯，借丁一下吧", "这通电话我要鸡听，你帮我一下")
            .forEach { assertTrue(it, PhoneAnswerCommand.matches(it)) }
        listOf("不要借丁", "不鸡听", "先别急着鸡听", "鸡听吗", "借丁？", "界定", "借丁是谁", "他刚才在说鸡听")
            .forEach { assertFalse(it, PhoneAnswerCommand.matches(it)) }
    }

    @Test fun rejectsNegativeAndAmbiguousAnswers() {
        listOf(
            "", "不接听", "不要接听", "拒绝接听", "不要接电话", "先别接",
            "接听还是不接听", "接听之后挂断", "好的", "可以", "好",
            "我在说接听电话", "请勿接听", "接听吗", "接听？", "要不要接听",
            "刚才是不是有人说接听", "张三来电，是否要接听？", "陌生号码来电是否要接听",
            "接听，算了别接", "接下来往左转", "把这件事接下去", "接下一个任务",
            "我要打开接听功能", "为什么要接听", "该不该接听", "我不希望现在接听",
        ).forEach { assertFalse(it, PhoneAnswerCommand.matches(it)) }
    }

    @Test fun resolvesExplicitRejectCommands() {
        listOf(
            "拒接", "拒绝接听", "挂断", "挂掉", "挂电话", "帮我挂断", "帮我挂掉",
            "把电话挂了", "挂了吧", "不接听", "不要接听", "不要接电话", "先别接",
            "别接电话", "请勿接听", "勿接",
        ).forEach {
            assertTrue(it, PhoneAnswerCommand.matchesReject(it))
            assertEquals(it, CallVoiceAction.REJECT, PhoneAnswerCommand.resolveAction(it))
        }
        assertEquals(CallVoiceAction.ANSWER, PhoneAnswerCommand.resolveAction("帮我接听"))
    }

    @Test fun rejectsAmbiguousOrNegatedRejectPhrases() {
        listOf(
            "", "好的", "可以", "不要挂断", "别挂断", "别挂了", "不要拒接",
            "挂断吗", "拒接？", "要不要挂断", "接听还是不接听", "接听之后挂断",
            "他刚才在说挂断", "挂断功能", "接下来往左转", "张三来电，是否要接听？",
        ).forEach {
            assertFalse(it, PhoneAnswerCommand.matchesReject(it))
            assertEquals(it, null, PhoneAnswerCommand.resolveAction(it))
        }
    }
}
