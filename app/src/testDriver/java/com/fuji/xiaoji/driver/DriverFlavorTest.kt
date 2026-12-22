package com.fuji.xiaoji.driver

import com.fuji.xiaoji.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class DriverFlavorTest {
    @Test
    fun driverUsesSeparateApplicationId() {
        assertEquals("driver", BuildConfig.FLAVOR)
        assertEquals("com.fuji.xiaoji.driver", BuildConfig.APPLICATION_ID)
    }
}
