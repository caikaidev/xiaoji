package com.fuji.xiaoji

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.fuji.xiaoji.permission.PermissionGuardActivity
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.foundation.service.KeepAlive
import com.fuji.foundation.update.UpdateManager
import com.fuji.xiaoji.service.XiaojiService
import com.fuji.xiaoji.voice.VoiceController

/** 首页与设置页复用原有权限和前台语音恢复逻辑；只有首页调用启动流程。 */
abstract class AppHostActivity : PermissionGuardActivity() {

    /** 打电话指令用；拒绝了也不影响其他功能，打电话会降级为打开拨号盘。 */
    private val callPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refresh()
    }

    private var pendingHomeStart = false
    private var checkUpdateOnStart = false

    protected fun startHomeServices(savedInstanceState: Bundle?) {
        pendingHomeStart = true
        checkUpdateOnStart = savedInstanceState == null
    }

    override fun onResume() {
        super.onResume()
        if (permissionGateBlocked) return
        refresh()
        if (pendingHomeStart) {
            pendingHomeStart = false
            KeepAlive.start(this, XiaojiService::class.java)
            if (checkUpdateOnStart) requestCallIfNeeded { UpdateManager.checkAndPrompt(this) }
        }
        val status = VoiceController.state.value.status
        if (KeepAlive.isRunning(this, XiaojiService::class.java) &&
            status in setOf(VoiceController.Status.NO_PERMISSION, VoiceController.Status.NO_MIC_ACCESS)
        ) {
            KeepAlive.start(this, XiaojiService::class.java)
        }
    }

    private fun missingCallPermissions() = CALL_PERMISSIONS.filter {
        ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
    }

    /** 缺电话 / 通讯录权限时先说明用途再申请；弹框关闭后执行 [then]。 */
    protected fun requestCallIfNeeded(then: () -> Unit = {}) {
        val missing = missingCallPermissions()
        if (missing.isEmpty() || isFinishing) {
            then()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.perm_call_title)
            .setMessage(R.string.perm_call_message)
            .setPositiveButton(R.string.perm_mic_grant) { _, _ -> callPermissions.launch(missing.toTypedArray()) }
            .setNegativeButton(R.string.perm_mic_later, null)
            .setOnDismissListener { then() }
            .show()
    }

    protected open fun refresh() = Unit

    companion object {
        private val CALL_PERMISSIONS = listOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_CONTACTS)
    }
}

