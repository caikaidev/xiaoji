package com.fuji.xiaoji.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BsdAlarmPreviewTest {
    @Test fun sameAlarmTypeOnDifferentChannelsOpensEachSource() {
        val sources = mapOf(5 to "ch1", 6 to "ch2", 7 to "ch3", 3 to "ch4")
        for ((channel, target) in sources) {
            for (detail in 0..8) assertEquals(target, BsdAlarmPreview.target(channel, detail, "", null))
        }
    }

    @Test fun unknownChannelUsesCalibratedDirectionOrOverview() {
        val targets = listOf("left", "right", "left", "right", "overview", "front", "overview", "overview", "behind")
        for ((detail, target) in targets.withIndex()) {
            assertEquals(target, BsdAlarmPreview.target(0, detail, null, null))
        }
        assertEquals("overview", BsdAlarmPreview.target(12, 99, null, null))
    }

    @Test fun delayedMediaReportsDoNotSwitchBackToPreviousCamera() {
        assertEquals("ch3", BsdAlarmPreview.target(7, 0, null, null))
        assertEquals("ch4", BsdAlarmPreview.target(3, 1, null, null))
        assertNull(BsdAlarmPreview.target(7, 0, "alarm.jpg", null))
        assertNull(BsdAlarmPreview.target(7, 0, "", "alarm.mp4"))
    }
}
