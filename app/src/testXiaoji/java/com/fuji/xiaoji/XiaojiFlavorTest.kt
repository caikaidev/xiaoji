package com.fuji.xiaoji

import org.junit.Assert.assertEquals
import org.junit.Test

class XiaojiFlavorTest {
    @Test
    fun xiaojiKeepsOriginalApplicationId() {
        assertEquals("xiaoji", BuildConfig.FLAVOR)
        assertEquals("com.fuji.xiaoji", BuildConfig.APPLICATION_ID)
    }
}
