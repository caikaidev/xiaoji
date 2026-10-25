package com.fuji.xiaoji.permission

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/** 业务页面统一复查权限；诊断和引导页不继承此类。 */
abstract class PermissionGuardActivity : AppCompatActivity() {
    protected var permissionGateBlocked = false
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissionGateBlocked = !StartupPermissions.requireReady(this)
    }

    override fun onResume() {
        super.onResume()
        if (!permissionGateBlocked) permissionGateBlocked = !StartupPermissions.requireReady(this)
    }
}
