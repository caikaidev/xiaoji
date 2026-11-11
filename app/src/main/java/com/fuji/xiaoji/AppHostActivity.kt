package com.fuji.xiaoji

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.fuji.xiaoji.permission.PermissionGuardActivity
import com.fuji.foundation.service.KeepAlive
import com.fuji.xiaoji.location.LocationSamplingService
import com.fuji.xiaoji.service.XiaojiService
import com.fuji.xiaoji.service.BootVoiceRecoveryPolicy
import com.fuji.xiaoji.voice.VoiceController
import timber.log.Timber

/** 首页与设置页复用原有权限和前台语音恢复逻辑；只有首页调用启动流程。 */
abstract class AppHostActivity : PermissionGuardActivity() {

    /** 打电话指令用；拒绝了也不影响其他功能，打电话会降级为打开拨号盘。 */
    private val callPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refresh()
    }

    private var pendingHomeStart = false
    private var requestCallOnStart = false
    private var waitingForCallPrompt = false

    protected fun startHomeServices(savedInstanceState: Bundle?) {
        pendingHomeStart = true
        requestCallOnStart = savedInstanceState == null
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 首页是 singleTask，温启动也必须使用这次请求的来源，不能沿用旧 Intent。
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (permissionGateBlocked) return
        refresh()
        val automaticRecovery = intent.getBooleanExtra(
            BootVoiceRecoveryPolicy.EXTRA_AUTOMATIC_BOOT_RECOVERY, false,
        )
        // 自动恢复仅影响本次前台切换，之后从最近任务或设置返回时仍要检测升级。
        intent.removeExtra(BootVoiceRecoveryPolicy.EXTRA_AUTOMATIC_BOOT_RECOVERY)
        if (automaticRecovery && (!KeepAlive.isActive(this) || !KeepAlive.isRestoreOnBootEnabled(this))) {
            // 自动请求排队期间可能已被用户停用；不能借首页启动重新置 active=true。
            pendingHomeStart = false
            requestCallOnStart = false
            Timber.i("BootVoiceRecovery home_start_cancelled")
            return
        }
        if (pendingHomeStart || KeepAlive.isActive(this)) LocationSamplingService.startIfAllowed(this)
        if (pendingHomeStart) {
            pendingHomeStart = false
            KeepAlive.start(this, XiaojiService::class.java)
            // 开机恢复不弹电话/通讯录或更新确认，避免引入另一道无关的手动操作。
            if (requestCallOnStart && !automaticRecovery) {
                waitingForCallPrompt = true
                requestCallIfNeeded {
                    waitingForCallPrompt = false
                    if (!isFinishing && !isDestroyed) onHomeForeground()
                }
                return
            }
        } else if (KeepAlive.isActive(this) && KeepAlive.isRunning(this, XiaojiService::class.java) &&
            VoiceController.state.value.status in setOf(
                VoiceController.Status.NO_PERMISSION, VoiceController.Status.NO_MIC_ACCESS,
            )
        ) {
            KeepAlive.start(this, XiaojiService::class.java)
        }
        if (!automaticRecovery && !waitingForCallPrompt) onHomeForeground()
    }

    /** 首页每次恢复前台时调用；首次启动等待电话权限说明关闭，开机自动恢复不打断用户。 */
    protected open fun onHomeForeground() = Unit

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


