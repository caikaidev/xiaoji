package com.fuji.xiaoji.camera

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VehiclePlateQueryTest {
    @Test fun readsTrimmedPlate() = runTest {
        val result = queryVehiclePlate { complete ->
            complete(VehiclePlateResult.fromNumber(" 沪A12345 "))
            true
        }
        assertEquals(VehiclePlateResult.Found("沪A12345"), result)
    }

    @Test fun retriesOnlyUnacceptedRequestsAndIgnoresOldCallbacks() = runTest {
        var calls = 0
        var oldCallback: ((VehiclePlateResult) -> Unit)? = null
        val result = queryVehiclePlate { complete ->
            calls++
            when (calls) {
                1 -> { oldCallback = complete; false }
                2 -> {
                    oldCallback?.invoke(VehiclePlateResult.Found("旧车牌"))
                    complete(VehiclePlateResult.Found("新车牌"))
                    true
                }
                else -> error("unexpected retry")
            }
        }
        assertEquals(2, calls)
        assertEquals(VehiclePlateResult.Found("新车牌"), result)
    }

    @Test fun unacceptedRequestsAreBounded() = runTest {
        var calls = 0
        val result = queryVehiclePlate { calls++; false }
        assertEquals(4, calls)
        assertEquals(VehiclePlateResult.NotAccepted, result)
    }

    @Test fun acceptedRequestDoesNotRetryOnTimeout() = runTest {
        var calls = 0
        val result = queryVehiclePlate { calls++; true }
        assertEquals(1, calls)
        assertEquals(VehiclePlateResult.Timeout, result)
    }

    @Test fun failureAndEmptyDoNotReplaceCachedPlate() = runTest {
        val state = VehiclePlateState().finish(VehiclePlateResult.Found("沪A12345"))
        assertTrue(state.fresh)
        val empty = queryVehiclePlate { complete ->
            complete(VehiclePlateResult.fromNumber("  "))
            true
        }
        assertEquals(VehiclePlateResult.Empty, empty)
        val failed = state.querying().finish(empty)
        assertEquals("沪A12345", failed.lastPlate)
        assertFalse(failed.fresh)
        assertTrue(failed.summary().startsWith("上次："))
        var calls = 0
        val error = queryVehiclePlate { complete ->
            calls++
            complete(VehiclePlateResult.Failed(123))
            true
        }
        assertEquals(1, calls)
        assertEquals(VehiclePlateResult.Failed(123), error)
        assertEquals("沪A12345", failed.finish(error).lastPlate)
    }
}
