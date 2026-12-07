package com.fuji.xiaoji.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HikPreviewSignalsTest {
    @Test fun turnsLaunchOnceUntilDirectionChangesOrEnds() {
        val signals = HikPreviewSignals()
        assertTrue(signals.onGear(GearSignal.LEFT))
        assertFalse(signals.onGear(GearSignal.LEFT))
        assertTrue(signals.onGear(GearSignal.RIGHT))
        assertFalse(signals.onGear(GearSignal.CLOSE))
        assertTrue(signals.onGear(GearSignal.RIGHT))
        assertTrue(signals.onGear(GearSignal.REVERSE))
        assertFalse(signals.onGear(GearSignal.REVERSE))
        assertTrue(signals.onGear(GearSignal.RIGHT))
    }

    @Test fun continuousCallbacksAllowVoiceReturnUntilAnotherAlarmStarts() {
        val signals = HikPreviewSignals()
        assertTrue(signals.onAlarm(0))
        assertFalse(signals.onAlarm(4_999))
        assertFalse(signals.onAlarm(8_000))
        assertFalse(signals.onAlarm(7_000))
        assertFalse(signals.onAlarm(12_999))
        assertTrue(signals.onAlarm(17_999))
    }
}
