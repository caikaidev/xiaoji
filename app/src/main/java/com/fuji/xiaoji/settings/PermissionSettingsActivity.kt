package com.fuji.xiaoji.settings

import android.content.Intent
import com.fuji.foundation.permission.checklist.PermissionChecklistActivity
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.R
import com.fuji.xiaoji.diagnostics.DiagnosticsActivity
import com.fuji.xiaoji.permission.StartupPermissions

/** 设置中的权限管理不停止服务、不清空返回栈，启动拦截仍由原入口负责。 */
class PermissionSettingsActivity : PermissionChecklistActivity() {
    override val requirements = StartupPermissions.requirements
    override val showDiagnostics = !BuildConfig.PRODUCTION
    override val isSettingsMode = true
    override val checklistTitle = R.string.settings_permissions_title

    override fun onRequirementsComplete() = finish()

    override fun openDiagnostics() {
        if (showDiagnostics) startActivity(Intent(this, DiagnosticsActivity::class.java))
    }
}
