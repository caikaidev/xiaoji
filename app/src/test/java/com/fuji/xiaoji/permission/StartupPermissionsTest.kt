package com.fuji.xiaoji.permission

import android.Manifest
import com.fuji.foundation.permission.checklist.ChecklistState
import com.fuji.foundation.permission.checklist.PermissionAccess
import com.fuji.foundation.permission.checklist.PermissionChecklist
import com.fuji.xiaoji.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupPermissionsTest {
    @Test fun microphoneIsTheOnlyMandatoryRuntimePermission() {
        val runtime = StartupPermissions.requirements.filter { it.required }.mapNotNull { it.access as? PermissionAccess.Runtime }
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), runtime.map { it.permission })
        assertFalse(StartupPermissions.requirements.any { it.id == "camera" })
        assertFalse(StartupPermissions.requirements.single { it.id == "call_phone" }.required)
    }

    @Test fun managedStartupSkipsUnknownVendorChecksButStillChecksDeniedAndCoreItems() {
        val items = StartupPermissions.startupItems(true) {
            if (it.id == "background_popup") ChecklistState.DENIED else ChecklistState.UNKNOWN
        }.map { it.id }
        assertTrue("microphone" in items && "background_popup" in items)
        assertFalse("background_power" in items || "auto_start" in items || "call_phone" in items)
        assertEquals(StartupPermissions.requirements, StartupPermissions.startupItems(false) { ChecklistState.UNKNOWN })
    }

    @Test fun locationFollowsFlavorLocationUploadFlag() {
        if (BuildConfig.LOCATION_UPLOAD_ENABLED) {
            val location = StartupPermissions.requirements.single { it.id == "location" }
            val runtime = location.access as PermissionAccess.Runtime
            assertFalse(location.required)
            assertEquals(Manifest.permission.ACCESS_COARSE_LOCATION, runtime.permission)
            assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), runtime.additionalPermissions)
        } else {
            assertFalse(StartupPermissions.requirements.any { it.id == "location" })
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun duplicateIdsAreRejectedInsteadOfSharingConfirmations() {
        val item = StartupPermissions.requirements.first()
        PermissionChecklist.validate(listOf(item, item.copy(title = "另一项")))
    }
}
