package com.fuji.xiaoji.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GearSignalTest {
    @Test fun exitAndEveryForwardGearClosePreview() {
        for (code in 0..15) assertEquals(GearSignal.CLOSE, GearSignal.fromCode(code))
    }

    @Test fun maneuverCodesSelectTheirPhysicalDirection() {
        assertEquals("behind", GearSignal.fromCode(16)?.position)
        assertEquals("left", GearSignal.fromCode(17)?.position)
        assertEquals("right", GearSignal.fromCode(18)?.position)
    }

    @Test fun invalidSignalsDoNotCloseOrOpenPreview() {
        listOf(null, -1, 19, 255).forEach { assertNull(GearSignal.fromCode(it)) }
    }
}
