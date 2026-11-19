package com.fuji.xiaoji.websocket

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkOutageTest {
    @Test fun `连续断线五分钟只提示一次且恢复后重新计时`() = runTest {
        val disconnected = MutableStateFlow(false)
        val events = mutableListOf<Boolean>()
        backgroundScope.launch { disconnected.prolongedOutage().collect { events += it } }
        runCurrent()
        disconnected.value = true
        advanceTimeBy(299_999)
        assertEquals(0, events.count { it })
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, events.count { it })
        advanceTimeBy(600_000)
        assertEquals(1, events.count { it })
        disconnected.value = false
        runCurrent()
        assertEquals(false, events.last())
        disconnected.value = true
        advanceTimeBy(300_000)
        runCurrent()
        assertEquals(2, events.count { it })
    }

    @Test fun `五分钟内恢复不提示`() = runTest {
        val disconnected = MutableStateFlow(true)
        val events = mutableListOf<Boolean>()
        backgroundScope.launch { disconnected.prolongedOutage().collect { events += it } }
        advanceTimeBy(299_000)
        disconnected.value = false
        advanceTimeBy(5_000)
        assertEquals(0, events.count { it })
    }
}
