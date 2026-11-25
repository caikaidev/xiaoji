package com.fuji.xiaoji.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateAnnouncerTest {
    @Test
    fun dropsDuplicateResultsBeforeAndDuringPlaybackWithoutQueuing() = runTest {
        val finish = CompletableDeferred<Unit>()
        val messages = mutableListOf<String>()
        val announcer = UpdateAnnouncer(this) { message ->
            messages += message
            finish.await()
        }

        announcer.announce()
        announcer.announce()
        runCurrent()
        announcer.announce()
        runCurrent()
        assertEquals(listOf("请先升级APP程序"), messages)

        finish.complete(Unit)
        runCurrent()
        assertEquals(1, messages.size)

        announcer.announce()
        runCurrent()
        assertEquals(2, messages.size)
    }

    @Test
    fun allowsAnotherAnnouncementAfterPlaybackFailure() = runTest {
        var attempts = 0
        val announcer = UpdateAnnouncer(this) {
            attempts++
            check(attempts > 1) { "模拟播放失败" }
        }

        announcer.announce()
        runCurrent()
        announcer.announce()
        runCurrent()

        assertEquals(2, attempts)
    }
}
