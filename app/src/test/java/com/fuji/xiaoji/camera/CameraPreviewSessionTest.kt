package com.fuji.xiaoji.camera

import org.junit.Assert.*
import org.junit.Test

class CameraPreviewSessionTest {
    @Test fun repeatedOpenAndModeChangeReuseOneLaunch() {
        val s = CameraPreviewSession()
        assertTrue(s.open(CameraMode.CH1)); val token = s.token
        assertFalse(s.open(CameraMode.CH2)); assertEquals(token, s.token)
        assertTrue(s.attach(token)); assertEquals(CameraMode.CH2, s.state.mode)
        assertFalse(s.open(CameraMode.CH3)); assertEquals("open", s.state.phase)
        assertFalse(s.state.frameReady)
    }
    @Test fun switchingFromReadyPreviewWaitsForNewFrame() {
        val s = CameraPreviewSession()
        s.open(CameraMode.CH2)
        s.attach(s.token)
        s.update(s.token, visible = true, frameReady = true)
        assertFalse(s.open(CameraMode.CH3))
        assertEquals(CameraMode.CH3, s.state.mode)
        assertFalse(s.state.frameReady)
        assertTrue(s.state.visible)
    }

    @Test fun closeDuringLaunchRejectsLatePage() {
        val s = CameraPreviewSession(); s.open(CameraMode.CH1); val token = s.token
        s.close(); assertFalse(s.attach(token)); s.detach(token)
        assertEquals("closed", s.state.phase)
    }
    @Test fun stalePageCannotChangeNewSession() {
        val s = CameraPreviewSession(); s.open(CameraMode.CH1); val old = s.token
        s.launchTimeout(old); assertEquals("LAUNCH_TIMEOUT", s.state.error)
        s.open(CameraMode.CH2); assertFalse(s.attach(old)); s.detach(old)
        assertEquals("opening", s.state.phase); assertEquals(CameraMode.CH2, s.state.mode)
        assertTrue(s.attach(s.token))
    }
    @Test fun closingRejectsReopenUntilDestruction() {
        val s = CameraPreviewSession(); s.open(CameraMode.CH1); s.attach(s.token); s.close()
        assertThrows(IllegalStateException::class.java) { s.open(CameraMode.CH2) }
        s.detach(s.token); assertTrue(s.open(CameraMode.CH2))
    }
    @Test fun visibilityAndFrameReadinessAreIndependent() {
        val s = CameraPreviewSession(); s.open(CameraMode.CH1); s.attach(s.token)
        s.update(s.token, visible = true); assertFalse(s.state.frameReady)
        s.update(s.token, frameReady = true); assertTrue(s.state.visible)
        s.update(s.token, visible = false); assertTrue(s.state.frameReady)
        s.close(); s.detach(s.token); assertFalse(s.state.frameReady)
    }
}
