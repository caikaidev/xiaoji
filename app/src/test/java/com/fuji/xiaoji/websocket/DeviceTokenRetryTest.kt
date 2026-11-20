package com.fuji.xiaoji.websocket

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DeviceTokenRetryTest {
    @Test fun `连续失败超过十次仍会继续且退避最多一分钟`() = runTest {
        var calls = 0
        val delays = mutableListOf<Long>()
        val start = testScheduler.currentTime
        retryDeviceToken(onFailure = { _, _, delay -> delays += delay }) {
            calls++
            if (calls <= 12) throw java.io.IOException()
        }
        assertEquals(13, calls)
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L) + List(8) { 60_000L }, delays)
        assertEquals(delays.sum(), testScheduler.currentTime - start)
    }

    @Test fun `成功后立即结束且新一轮重新计数`() = runTest {
        repeat(2) {
            var calls = 0
            retryDeviceToken(onFailure = { _, _, _ -> }) {
                calls++
                if (calls < 3) throw java.io.IOException()
            }
            assertEquals(3, calls)
        }
    }

    @Test fun `取消不计为失败且不重试`() = runTest {
        var failures = 0
        try {
            retryDeviceToken(onFailure = { _, _, _ -> failures++ }) { throw CancellationException() }
            fail("应传播取消")
        } catch (_: CancellationException) {
            assertEquals(0, failures)
        }
    }
}
