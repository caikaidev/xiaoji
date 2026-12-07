package com.fuji.xiaoji.camera

import org.junit.Assert.*
import org.junit.Test

class CameraPreviewSessionTest {
    @Test fun wholeGearFrameKeepsTheLogicalChannelAndSwitchesFramingWithoutRelaunch() {
        val session = CameraPreviewSession()
        session.open(CameraMode.CH4, wholeInput = true)
        val token = session.token
        session.attach(token)
        session.update(token, visible = true, frameReady = true)
        assertEquals(CameraMode.CH4, session.state.mode)
        assertEquals(CameraMode.OVERVIEW, session.state.renderMode)
        assertTrue(session.state.isCurrentMode(CameraMode.CH4, wholeInput = true))
        assertFalse(session.state.isCurrentMode(CameraMode.CH4))
        assertFalse(session.state.showsOverviewPicture(windowFocused = true))

        assertFalse(session.open(CameraMode.CH4))
        assertEquals(token, session.token)
        assertEquals(CameraMode.CH4, session.state.renderMode)
        assertFalse(session.state.frameReady)
        session.select(token, CameraMode.CH4, wholeInput = true)
        session.select(token, CameraMode.CH3)
        assertEquals(CameraMode.CH3, session.state.renderMode)
    }

    @Test fun alarmKeepsAnOpeningOrVisibleOrdinaryPreviewRegardlessOfChannelOrFirstFrame() {
        for (mode in listOf(CameraMode.CH2, CameraMode.OVERVIEW)) {
            val session = CameraPreviewSession()
            session.open(mode)
            val page = session.token
            assertTrue(session.keepPreviewDuringBsd(null, ownerAvailable = false))
            session.attach(page)
            assertTrue(session.keepPreviewDuringBsd(null, ownerAvailable = true))
            session.update(page, visible = true)
            assertTrue(session.keepPreviewDuringBsd(null, ownerAvailable = true))
            session.update(page, frameReady = true)
            assertTrue(session.keepPreviewDuringBsd(page - 1, ownerAvailable = true))
            assertFalse(session.keepPreviewDuringBsd(null, ownerAvailable = false))
            session.update(page, visible = false)
            assertFalse(session.keepPreviewDuringBsd(null, ownerAvailable = true))
            session.close()
            assertFalse(session.keepPreviewDuringBsd(null, ownerAvailable = true))
            session.detach(page)
            assertFalse(session.keepPreviewDuringBsd(null, ownerAvailable = false))
        }
    }

    @Test fun alarmOwnedPreviewStillAcceptsRepeatedAlarmsDuringLaunchAndDisplay() {
        val session = CameraPreviewSession()
        session.open(CameraMode.OVERVIEW)
        val page = session.token
        assertFalse(session.keepPreviewDuringBsd(page, ownerAvailable = false))
        session.attach(page)
        session.update(page, visible = true, frameReady = true)
        assertFalse(session.keepPreviewDuringBsd(page, ownerAvailable = true))
    }

    @Test fun eachAlarmTargetsTheSameAttachedPageEvenWhenPictureIsReady() {
        val session = CameraPreviewSession()
        session.open(CameraMode.OVERVIEW)
        val page = session.token
        assertFalse(session.hasOpenBsdPage(page, ownerAvailable = false))
        session.attach(page)
        assertTrue(session.hasOpenBsdPage(page, ownerAvailable = true))
        session.update(page, visible = true, frameReady = true)
        assertTrue(session.hasOpenBsdPage(page, ownerAvailable = true))
        assertFalse(session.hasOpenBsdPage(page, ownerAvailable = false))
        assertFalse(session.hasOpenBsdPage(page - 1, ownerAvailable = true))
        session.close()
        assertFalse(session.hasOpenBsdPage(page, ownerAvailable = true))
    }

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

    @Test fun repeatedOverviewIsCurrentAcrossStartupAndFirstFrame() {
        val session = CameraPreviewSession()
        val alarmMode = CameraMode.OVERVIEW
        session.open(alarmMode)
        assertTrue(session.state.isCurrentMode(alarmMode))
        session.attach(session.token)
        assertTrue(session.state.isCurrentMode(alarmMode))
        assertFalse(session.state.backgrounded)
        session.update(session.token, visible = true)
        assertFalse(session.state.frameReady)
        assertTrue(session.state.isCurrentMode(alarmMode))
        session.update(session.token, frameReady = true)
        assertTrue(session.state.isCurrentMode(alarmMode))
        assertFalse(session.state.isCurrentMode(CameraMode.CH3))
        session.update(session.token, visible = false)
        assertTrue(session.state.backgrounded)
        assertTrue(session.state.isCurrentMode(alarmMode))
    }

    @Test fun bsdRenewalRetainsTheOwnedPageBeforeAnotherOpenAndDropsItOnExit() {
        val session = CameraPreviewSession()
        session.open(CameraMode.OVERVIEW)
        val ownedPage = session.token
        assertNull(session.currentBsdPage(null, finishing = false))
        assertEquals(ownedPage, session.currentBsdPage(ownedPage, finishing = false))
        session.attach(ownedPage)
        assertEquals(ownedPage, session.currentBsdPage(ownedPage, finishing = false))
        assertNull(session.currentBsdPage(ownedPage, finishing = true))
        session.close()
        assertNull(session.currentBsdPage(ownedPage, finishing = false))
        session.detach(ownedPage)
        session.open(CameraMode.CH4)
        assertNull(session.currentBsdPage(ownedPage, finishing = false))
    }

    @Test fun alarmNeedsVisibleFocusedOverviewWithAFrameAndNoError() {
        val displayed = CameraPreviewSession.State(phase = "open", mode = CameraMode.OVERVIEW,
            visible = true, frameReady = true)
        assertTrue(displayed.showsOverviewPicture(windowFocused = true))
        assertFalse(displayed.showsOverviewPicture(windowFocused = false))
        assertFalse(displayed.copy(phase = "closing").showsOverviewPicture(true))
        assertFalse(displayed.copy(visible = false).showsOverviewPicture(true))
        assertFalse(displayed.copy(frameReady = false).showsOverviewPicture(true))
        assertFalse(displayed.copy(mode = CameraMode.CH3).showsOverviewPicture(true))
        assertFalse(displayed.copy(error = "相机断开").showsOverviewPicture(true))
    }

    @Test fun failedClosingAndClosedPreviewsDoNotSuppressSameChannel() {
        val session = CameraPreviewSession()
        val rear = CameraMode.CH2
        session.open(rear)
        session.attach(session.token)
        session.update(session.token, visible = true, error = "取流失败")
        assertFalse(session.state.isCurrentMode(rear))
        session.update(session.token, error = null)
        session.close()
        assertFalse(session.state.isCurrentMode(rear))
        session.detach(session.token)
        assertFalse(session.state.isCurrentMode(rear))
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
