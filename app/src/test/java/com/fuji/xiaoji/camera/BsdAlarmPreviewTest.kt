package com.fuji.xiaoji.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BsdAlarmPreviewTest {
    @Test fun sameAlarmTypeOnDifferentChannelsOpensEachSource() {
        val sources = mapOf(5 to "ch1", 6 to "ch2", 7 to "ch3", 3 to "ch4")
        for ((channel, target) in sources) {
            for (detail in 0..8) assertEquals(target, BsdAlarmPreview.decide(channel, detail, "", null).target)
        }
    }

    @Test fun unknownChannelUsesCalibratedDirectionOrOverview() {
        val targets = listOf("left", "right", "left", "right", "overview", "front", "overview", "overview", "behind")
        for ((detail, target) in targets.withIndex()) {
            assertEquals(target, BsdAlarmPreview.decide(0, detail, null, null).target)
        }
        assertEquals("overview", BsdAlarmPreview.decide(12, 99, null, null).target)
    }

    @Test fun unmappedType255DoesNotOpenOrReplacePreview() {
        assertEquals("right", BsdAlarmPreview.decide(8, 3, null, null).target)
        val unknown = BsdAlarmPreview.decide(8, 255, null, null)
        assertNull(unknown.target)
        assertEquals("unmapped_detail_255", unknown.reason)
        assertEquals("ch3", BsdAlarmPreview.decide(7, 255, null, null).target)
    }

    @Test fun delayedMediaReportsDoNotSwitchBackToPreviousCamera() {
        assertEquals("ch3", BsdAlarmPreview.decide(7, 0, null, null).target)
        assertEquals("ch4", BsdAlarmPreview.decide(3, 1, null, null).target)
        assertNull(BsdAlarmPreview.decide(7, 0, "alarm.jpg", null).target)
        assertNull(BsdAlarmPreview.decide(7, 0, "", "alarm.mp4").target)
    }
}
