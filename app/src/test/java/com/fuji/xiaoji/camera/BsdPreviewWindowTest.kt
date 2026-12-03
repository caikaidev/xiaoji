package com.fuji.xiaoji.camera

import com.fuji.xiaoji.camera.BsdPreviewAction.*
import org.junit.Assert.assertEquals
import org.junit.Test

class BsdPreviewWindowTest {
    private val preview = BsdWindow(displayId = 2, taskId = 9, focused = true)
    private val home = BsdWindow(displayId = 2, taskId = 4, focused = true)
    private val open = CameraPreviewSession.State(phase = "open", visible = true, frameReady = true)

    @Test fun focusedHomeBeatsBothOldAndMissingFrames() {
        assertEquals(BRING_TO_FRONT, bsdPreviewAction(home, preview, open, true, 12, false))
        assertEquals(BRING_TO_FRONT, bsdPreviewAction(home, preview.copy(focused = false),
            open.copy(frameReady = false), true, null, false))
    }

    @Test fun anotherDisplayDoesNotInterruptFocusedPreview() {
        assertEquals(SHOWING, bsdPreviewAction(home.copy(displayId = 0), preview, open, true, 22, false))
        assertEquals(WAIT_WINDOW, bsdPreviewAction(home.copy(displayId = 0),
            preview.copy(focused = false), open, true, 22, false))
    }

    @Test fun freshFramesAreRequiredForShowing() {
        assertEquals(WAIT_FRAME, bsdPreviewAction(null, preview, open, true, null, false))
        assertEquals(WAIT_FRAME, bsdPreviewAction(null, preview, open, true, FRAME_FRESH_MS, false))
        assertEquals(SHOWING, bsdPreviewAction(null, preview, open, true, FRAME_FRESH_MS - 1, false))
        assertEquals(WAIT_FRAME, bsdPreviewAction(null, preview, open.copy(frameReady = false), true, 1, false))
    }

    @Test fun focusHandoffWaitsUntilConfirmedOrStopped() {
        val paused = open.copy(visible = false, hasBeenVisible = true)
        assertEquals(WAIT_WINDOW, bsdPreviewAction(null, preview.copy(focused = false), paused, true, 5, false))
        assertEquals(BRING_TO_FRONT, bsdPreviewAction(null, preview.copy(focused = false), paused, true, 5, true))
    }

    @Test fun incompleteAndStaleWindowsCannotClaimAlarm() {
        assertEquals(WAIT_WINDOW, bsdPreviewAction(home, null, open, true, 1, false))
        assertEquals(WAIT_WINDOW, bsdPreviewAction(home, preview.copy(displayId = null), open, true, 1, false))
        assertEquals(WAIT_WINDOW, bsdPreviewAction(home, preview, open.copy(phase = "opening"), true, 1, false))
        assertEquals(WAIT_WINDOW, bsdPreviewAction(home, preview, open.copy(phase = "closing"), true, 1, false))
        assertEquals(WAIT_WINDOW, bsdPreviewAction(home, preview, open, false, 1, false))
    }
}
