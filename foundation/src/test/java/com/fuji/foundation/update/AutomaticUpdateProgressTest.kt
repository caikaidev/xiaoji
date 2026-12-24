package com.fuji.foundation.update

import org.junit.Assert.assertEquals
import org.junit.Test

class AutomaticUpdateProgressTest {
    @Test fun idleWithoutTask() {
        assertEquals(AutomaticUpdateProgress.Idle, AutomaticUpdateProgress.from(null, false))
    }

    @Test fun showsRealPercentageOnlyWithKnownSize() {
        assertEquals(AutomaticUpdateProgress.Downloading(48),
            AutomaticUpdateProgress.from(ApkDownloadProgress(48, 100), false))
        assertEquals(AutomaticUpdateProgress.Downloading(99),
            AutomaticUpdateProgress.from(ApkDownloadProgress(100, 100), false))
        assertEquals(AutomaticUpdateProgress.Downloading(null),
            AutomaticUpdateProgress.from(ApkDownloadProgress(48, -1), false))
        assertEquals(AutomaticUpdateProgress.Downloading(null),
            AutomaticUpdateProgress.from(ApkDownloadProgress(-1, 100), false))
    }

    @Test fun installingTakesPrecedenceOverDownloading() {
        assertEquals(AutomaticUpdateProgress.Installing, AutomaticUpdateProgress.from(null, true))
        assertEquals(AutomaticUpdateProgress.Installing,
            AutomaticUpdateProgress.from(ApkDownloadProgress(100, 100), true))
    }
}
