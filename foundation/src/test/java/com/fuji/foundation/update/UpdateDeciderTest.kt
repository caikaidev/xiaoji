package com.fuji.foundation.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateDeciderTest {

    private fun info(
        versionCode: Long? = 5,
        minSupport: Long? = null,
        url: String? = "https://example.com/app.apk",
        deviceList: List<String>? = null,
    ) = UpdateInfo(versionCode, "1.5", "a#b", minSupport, url, deviceList)

    @Test
    fun newerVersion_isAvailable() {
        val result = UpdateDecider.decide(info(), currentVersionCode = 4, deviceId = "D1")
        assertEquals(UpdateResult.UpdateAvailable(info(), force = false), result)
    }

    @Test
    fun sameVersion_canBeReinstalledWithoutForcing() {
        val offered = info(minSupport = 6, deviceList = listOf("D1"))
        assertEquals(UpdateResult.UpdateAvailable(offered, force = false), UpdateDecider.decide(offered, 5, "D1"))
        assertTrue(UpdateDecider.decide(offered, 5, "D2") is UpdateResult.NoUpdate)
    }

    @Test
    fun olderVersion_noUpdate() {
        assertTrue(UpdateDecider.decide(info(), 6, "D1") is UpdateResult.NoUpdate)
    }

    @Test
    fun belowMinSupport_isForced() {
        val result = UpdateDecider.decide(info(minSupport = 3), 2, "D1") as UpdateResult.UpdateAvailable
        assertTrue(result.force)
        val notForced = UpdateDecider.decide(info(minSupport = 3), 3, "D1") as UpdateResult.UpdateAvailable
        assertFalse(notForced.force)
    }

    @Test
    fun missingFields_areErrors() {
        assertTrue(UpdateDecider.decide(info(versionCode = null), 1, "D1") is UpdateResult.Error)
        assertTrue(UpdateDecider.decide(info(url = " "), 1, "D1") is UpdateResult.Error)
    }

    @Test
    fun whitelist_blocksOtherDevices() {
        val i = info(deviceList = listOf(" D1 ", "D2"))
        assertTrue(UpdateDecider.decide(i, 1, "D1") is UpdateResult.UpdateAvailable)
        assertTrue(UpdateDecider.decide(i, 1, "D3") is UpdateResult.NoUpdate)
        assertTrue(UpdateDecider.decide(i, 1, null) is UpdateResult.NoUpdate)
    }

    @Test
    fun whitelist_emptyOrNull_allowsAll() {
        assertTrue(UpdateDecider.isDeviceAllowed(null, "X"))
        assertTrue(UpdateDecider.isDeviceAllowed(emptyList(), "X"))
        assertTrue(UpdateDecider.isDeviceAllowed(listOf(" ", ""), null))
    }

    @Test
    fun whitelist_prefixWildcard() {
        val rules = listOf("TEST-*")
        assertTrue(UpdateDecider.isDeviceAllowed(rules, "TEST-001"))
        assertFalse(UpdateDecider.isDeviceAllowed(rules, "PROD-001"))
        assertTrue(UpdateDecider.isDeviceAllowed(listOf("*"), "anything"))
    }

    @Test
    fun displayContent_splitsByHash() {
        assertEquals("a\nb", info().displayContent)
    }
}
