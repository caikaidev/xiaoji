package com.fuji.xiaoji.permission

import android.Manifest
import com.fuji.foundation.permission.checklist.PermissionAccess
import com.fuji.foundation.permission.checklist.PermissionChecklist
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupPermissionsTest {
    @Test fun microphoneAndCameraAreMandatoryRuntimePermissions() {
        listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA).forEach { permission ->
            assertTrue(StartupPermissions.requirements.any {
                it.required && (it.access as? PermissionAccess.Runtime)?.permission == permission
            })
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun duplicateIdsAreRejectedInsteadOfSharingConfirmations() {
        val item = StartupPermissions.requirements.first()
        PermissionChecklist.validate(listOf(item, item.copy(title = "另一项")))
    }
}
