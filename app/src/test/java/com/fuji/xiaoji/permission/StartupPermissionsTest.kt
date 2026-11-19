package com.fuji.xiaoji.permission

import android.Manifest
import com.fuji.foundation.permission.checklist.PermissionAccess
import com.fuji.foundation.permission.checklist.PermissionChecklist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupPermissionsTest {
    @Test fun microphoneCameraAndOutgoingCallsAreMandatoryRuntimePermissions() {
        listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
            Manifest.permission.CALL_PHONE,
        ).forEach { permission ->
            assertTrue(StartupPermissions.requirements.any {
                it.required && (it.access as? PermissionAccess.Runtime)?.permission == permission
            })
        }
    }

    @Test fun locationIsOptionalAndRequestsBothAccuracyLevelsTogether() {
        val location = StartupPermissions.requirements.single { it.id == "location" }
        val runtime = location.access as PermissionAccess.Runtime
        assertFalse(location.required)
        assertEquals(Manifest.permission.ACCESS_COARSE_LOCATION, runtime.permission)
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), runtime.additionalPermissions)
    }

    @Test(expected = IllegalArgumentException::class)
    fun duplicateIdsAreRejectedInsteadOfSharingConfirmations() {
        val item = StartupPermissions.requirements.first()
        PermissionChecklist.validate(listOf(item, item.copy(title = "另一项")))
    }
}
