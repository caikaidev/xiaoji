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

    @Test fun parsesHostJsonArrayAndPlainNumericString() {
        val inputs = mapOf(
            """[{"gear":0}]""" to GearSignal.CLOSE,
            """[{"gear":16}]""" to GearSignal.REVERSE,
            """ [{"gear":17}] """ to GearSignal.LEFT,
            """[{"gear":18}]""" to GearSignal.RIGHT,
            " 17 " to GearSignal.LEFT,
        )
        for ((raw, signal) in inputs) assertEquals(signal, GearSignal.fromCode(GearSignal.parseCallbackCode(raw)))
    }

    @Test fun ignoresMalformedOrAmbiguousCallback() {
        val inputs = listOf(
            null, "", "[]", "[{", "[16]", """[{"other":16}]""",
            """[{"gear":null}]""", """[{"gear":17.5}]""", """[{"gear":true}]""",
            """[{"gear":17},{"gear":18}]""", """[{"gear":16}] extra""",
            """[{"gear":19}]""",
        )
        for (raw in inputs) assertNull(raw, GearSignal.fromCode(GearSignal.parseCallbackCode(raw)))
    }

    @Test fun invalidSignalsDoNotCloseOrOpenPreview() {
        listOf(null, -1, 19, 255).forEach { assertNull(GearSignal.fromCode(it)) }
    }
}
