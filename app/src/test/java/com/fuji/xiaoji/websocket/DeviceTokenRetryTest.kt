package com.fuji.xiaoji.websocket

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DeviceTokenRetryTest {
    @Test fun `前台恢复失败时只请求一次`() = runTest {
        var calls = 0
        val failures = mutableListOf<Boolean>()
        val start = testScheduler.currentTime
        retryDeviceToken(maxAttempts = 1, onFailure = { _, _, retry -> failures += retry }) {
            calls++
            throw java.io.IOException()
        }
        assertEquals(1, calls)
        assertEquals(listOf(false), failures)
        assertEquals(start, testScheduler.currentTime)
    }

    @Test fun `连续失败仅请求十次且最后一次不再等待`() = runTest {
        var calls = 0
        val failures = mutableListOf<Pair<Int, Boolean>>()
        val start = testScheduler.currentTime
        retryDeviceToken(onFailure = { _, attempt, retry -> failures += attempt to retry }) {
            calls++
            throw java.io.IOException()
        }
        assertEquals(10, calls)
        assertEquals(45_000L, testScheduler.currentTime - start)
        assertEquals((1..10).map { it to (it < 10) }, failures)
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
