package com.fuji.xiaoji.permission

import android.content.Intent
import android.os.Bundle
import com.fuji.foundation.permission.checklist.PermissionChecklistActivity
import com.fuji.foundation.service.KeepAlive
import com.fuji.foundation.service.KeepAliveNotification
import com.fuji.xiaoji.MainActivity
import com.fuji.xiaoji.diagnostics.DiagnosticsActivity
import com.fuji.xiaoji.location.LocationSamplingService
import com.fuji.xiaoji.service.XiaojiService
import com.fuji.xiaoji.voice.VoiceController

class StartupPermissionActivity : PermissionChecklistActivity() {
    override val requirements = StartupPermissions.requirements

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VoiceController.stop()
        LocationSamplingService.stop(this)
        KeepAlive.stop(this, XiaojiService::class.java)
        KeepAliveNotification.ensureChannel(this)
    }

    override fun onRequirementsComplete() {
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    override fun openDiagnostics() {
        startActivity(Intent(this, DiagnosticsActivity::class.java))
    }
}
