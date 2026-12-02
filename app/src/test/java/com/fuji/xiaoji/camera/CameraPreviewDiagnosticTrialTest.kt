package com.fuji.xiaoji.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraPreviewDiagnosticTrialTest {
    private val trial = CameraPreviewDiagnosticTrial
    private val live = CameraPreviewDiagnosticTrial.Mode.LIVE
    private val fixed = CameraPreviewDiagnosticTrial.Mode.FIXED

    @Test fun waitForRightSkipsOtherSignalsAndBindsOnceOnACompatiblePage() {
        trial.arm(fixed, now = 100, target = "right")
        assertNull(trial.bind(1, now = 110, signal = "bsd"))
        assertNull(trial.bind(2, now = 120, signal = "left"))
        assertNull(trial.bind(2, now = 130, signal = "right", currentMode = live))
        assertEquals(fixed, trial.bind(2, now = 140, signal = "right", currentMode = fixed))
        assertNull(trial.bind(2, now = 150, signal = "right", currentMode = fixed))
        assertEquals(fixed, trial.modeFor(2, now = 160))
        trial.finishIfOtherSignal(1, "bsd")
        trial.finishIfOtherSignal(2, "right")
        assertEquals(fixed, trial.modeFor(2, now = 170))
        trial.finishIfOtherSignal(2, "bsd")
        assertNull(trial.modeFor(2, now = 180))
    }

    @Test fun pendingTrialSurvivesUnrelatedPageReadsAndClosesThenBindsOnce() {
        trial.arm(fixed, now = 1_000)
        assertNull(trial.modeFor(9, now = 2_000))
        trial.finish(9)
        assertEquals(fixed, trial.bind(10, now = 120_999))
        assertNull(trial.bind(11, now = 121_000))
        assertEquals(fixed, trial.modeFor(10, now = 121_000))
        trial.finish(9)
        assertEquals(fixed, trial.modeFor(10, now = 121_001))
        trial.finish(10)
        assertNull(trial.modeFor(10, now = 121_002))
        assertNull(trial.bind(12, now = 121_002))
    }

    @Test fun expiredWaitCannotBindAndExplicitManualTrialSupersedesAnArmedWait() {
        trial.arm(live, now = 0)
        assertNull(trial.bind(1, now = 120_000))
        trial.arm(fixed, now = 200_000)
        trial.bindImmediate(5, live, now = 200_010)
        assertEquals(live, trial.modeFor(5, now = 200_011))
        assertNull(trial.modeFor(6, now = 200_011))
        assertNull(trial.bind(6, now = 200_012))
        assertNull(trial.modeFor(5, now = 220_010))
        assertNull(trial.bind(7, now = 220_011))
    }

    @Test fun lateCloseFromPreviousTrialCannotCancelANewWait() {
        trial.bindImmediate(40, fixed, now = 0)
        trial.arm(live, now = 50)
        trial.finish(40)
        assertEquals(live, trial.bind(41, now = 60))
        assertNull(trial.modeFor(40, now = 60))
        trial.finish(41)
    }
}
