package com.fuji.xiaoji.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraModeTest {

    @Test
    fun overviewCentersWholeFrameWithBarsAboveAndBelow() {
        val t = CameraMode.OVERVIEW.transform(1920, 1200, 960, 480)!!
        assertEquals(2f, t.scaleX)
        assertEquals(2f, t.scaleY)
        assertEquals(0f, t.translateX)
        assertEquals(120f, t.translateY)
    }

    @Test
    fun wideSurveySurfacePreservesTheEntire720pFrame() {
        val t = CameraMode.OVERVIEW.transform(1130, 324, 1280, 720)!!
        assertEquals(0.45f, t.scaleX, 0.0001f)
        assertEquals(t.scaleX, t.scaleY, 0.0001f)
        assertEquals(277f, t.translateX, 0.001f)
        assertEquals(0f, t.translateY, 0.001f)
    }

    @Test
    fun quadrantsMapToTheirCorner() {
        // 合成帧 960x480，每个象限 480x240，铺满 1920x1200
        val expected = mapOf(
            CameraMode.CH1 to (0f to 0f),
            CameraMode.CH2 to (-1920f to 0f),
            CameraMode.CH3 to (0f to -1200f),
            CameraMode.CH4 to (-1920f to -1200f),
        )
        expected.forEach { (mode, offset) ->
            val t = mode.transform(1920, 1200, 960, 480)!!
            assertEquals(4f, t.scaleX)
            assertEquals(5f, t.scaleY)
            assertEquals(offset.first, t.translateX)
            assertEquals(offset.second, t.translateY)
        }
    }

    @Test
    fun quadrantOriginLandsOnViewOrigin() {
        // 视频4 的象限左上角是帧内 (480, 240)，变换后应落在视图 (0, 0)
        val t = CameraMode.CH4.transform(1280, 800, 960, 480)!!
        assertEquals(0f, 480 * t.scaleX + t.translateX)
        assertEquals(0f, 240 * t.scaleY + t.translateY)
    }

    @Test
    fun invalidSizeReturnsNull() {
        assertNull(CameraMode.CH1.transform(0, 800, 960, 480))
        assertNull(CameraMode.OVERVIEW.transform(1280, 800, 0, 0))
    }
}
