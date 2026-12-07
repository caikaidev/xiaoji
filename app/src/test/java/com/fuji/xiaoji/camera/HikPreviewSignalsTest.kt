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

    @Test fun activeGearHoldsPreviewUntilNeutral() {
        val signals = HikPreviewSignals()
        assertFalse(signals.gearNeedsPreview)
        for (gear in listOf(GearSignal.LEFT, GearSignal.RIGHT, GearSignal.REVERSE)) {
            signals.onGear(gear)
            assertTrue(signals.gearNeedsPreview)
        }
        signals.onGear(GearSignal.CLOSE)
        assertFalse(signals.gearNeedsPreview)
    }
}
