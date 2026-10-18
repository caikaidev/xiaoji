package com.fuji.foundation.permission

import org.junit.Assert.assertEquals
import org.junit.Test

class RomTest {
    @Test
    fun detect_commonManufacturers() {
        assertEquals(Rom.XIAOMI, Rom.detect("Xiaomi", "Redmi"))
        assertEquals(Rom.HONOR, Rom.detect("HONOR", "HONOR"))
        assertEquals(Rom.HUAWEI, Rom.detect("HUAWEI", "HUAWEI"))
        assertEquals(Rom.ONEPLUS, Rom.detect("OnePlus", "OnePlus"))
        assertEquals(Rom.OPPO, Rom.detect("realme", "realme"))
        assertEquals(Rom.VIVO, Rom.detect("vivo", "iQOO"))
        assertEquals(Rom.SAMSUNG, Rom.detect("samsung", "samsung"))
        assertEquals(Rom.OTHER, Rom.detect("Google", "google"))
        assertEquals(Rom.OTHER, Rom.detect(null, null))
    }
}
