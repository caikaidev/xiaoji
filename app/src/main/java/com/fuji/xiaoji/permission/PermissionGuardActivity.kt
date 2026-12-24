package com.fuji.xiaoji.permission

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import com.fuji.foundation.update.RequiredUpdate
import com.fuji.foundation.update.UpdateManager

/** 业务页面统一复查权限；诊断和引导页不继承此类。 */
abstract class PermissionGuardActivity : AppCompatActivity() {
    protected var permissionGateBlocked = false
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissionGateBlocked = !StartupPermissions.requireReady(this)
        UpdateManager.observeReadyUpdate(this) { !permissionGateBlocked }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                RequiredUpdate.required.collect { required ->
                    if (required && !permissionGateBlocked) UpdateManager.checkAndPrompt(this@PermissionGuardActivity)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!permissionGateBlocked) permissionGateBlocked = !StartupPermissions.requireReady(this)
        if (!permissionGateBlocked) UpdateManager.resumePendingInstallation(this)
        if (!permissionGateBlocked && com.fuji.foundation.update.RequiredUpdate.required.value)
            com.fuji.foundation.update.UpdateManager.checkAndPrompt(this)
    }
}
