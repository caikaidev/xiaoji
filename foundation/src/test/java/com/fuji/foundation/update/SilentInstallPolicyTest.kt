package com.fuji.foundation.update

import org.junit.Assert.*
import org.junit.Test

class SilentInstallPolicyTest {
    @Test fun checksPackageVersionAndExactSignature() {
        val signers = setOf("platform")
        fun check(pkg: String, version: Long, certs: Set<String>) =
            SilentInstallPolicy.canInstall("car", pkg, 18, version, signers, certs)
        assertTrue(check("car", 19, signers))
        assertTrue(check("car", 18, signers))
        assertFalse(check("car", 17, signers))
        assertFalse(check("driver", 19, signers))
        assertFalse(check("car", 19, setOf("other")))
        assertFalse(check("car", 19, emptySet()))
        assertFalse(SilentInstallPolicy.canInstall("car", "car", 18, 19, emptySet(), emptySet()))
    }

    @Test fun requiresActualReplacementAndMatchingVersion() {
        assertTrue(SilentInstallPolicy.isReplacement(10L, 20L, 19, 19))
        assertFalse(SilentInstallPolicy.isReplacement(10L, 10L, 19, 19))
        assertFalse(SilentInstallPolicy.isReplacement(10L, 20L, 19, 18))
        assertFalse(SilentInstallPolicy.isReplacement(-1L, 20L, 19, 19))
        // 同版本覆盖仍应识别为真正的安装。
        assertTrue(SilentInstallPolicy.isReplacement(10L, 20L, 18, 18))
    }
}
