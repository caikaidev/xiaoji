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
import com.fuji.foundation.update.SilentUpdateReceiver
import com.fuji.xiaoji.location.LocationSamplingService
import com.fuji.xiaoji.service.XiaojiService
import com.fuji.xiaoji.service.BootVoiceRecoveryPolicy
import com.fuji.xiaoji.voice.VoiceController
import timber.log.Timber

/** 首页与设置页复用原有权限和前台语音恢复逻辑；只有首页调用启动流程。 */
abstract class AppHostActivity : PermissionGuardActivity() {

    /** 通讯录仍可选，拨打电话权限由启动清单统一检查。 */
    private val contactsPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refresh()
    }

    private var pendingHomeStart = false
    private var requestContactsOnStart = false
    private var waitingForContactsPrompt = false

    protected fun startHomeServices(savedInstanceState: Bundle?) {
        pendingHomeStart = true
        requestContactsOnStart = savedInstanceState == null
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
        val updateRecovery = BuildConfig.FLAVOR == "xiaoji" &&
            intent.getBooleanExtra(SilentUpdateReceiver.EXTRA_RELAUNCHED_AFTER_UPDATE, false)
        if (updateRecovery) Timber.i("SilentUpdate home_resumed version=%d", BuildConfig.VERSION_CODE)
        intent.removeExtra(SilentUpdateReceiver.EXTRA_RELAUNCHED_AFTER_UPDATE)
        // 自动恢复仅影响本次前台切换，之后从最近任务或设置返回时仍要检测升级。
        intent.removeExtra(BootVoiceRecoveryPolicy.EXTRA_AUTOMATIC_BOOT_RECOVERY)
        if (automaticRecovery && (!KeepAlive.isActive(this) || !KeepAlive.isRestoreOnBootEnabled(this))) {
            // 自动请求排队期间可能已被用户停用；不能借首页启动重新置 active=true。
            pendingHomeStart = false
            requestContactsOnStart = false
            Timber.i("BootVoiceRecovery home_start_cancelled")
            return
        }
        if (BuildConfig.LOCATION_UPLOAD_ENABLED && (pendingHomeStart || KeepAlive.isActive(this))) {
            LocationSamplingService.startIfAllowed(this)
        }
        if (pendingHomeStart) {
            pendingHomeStart = false
            KeepAlive.start(this, XiaojiService::class.java)
            // 开机或静默升级恢复不弹可选的通讯录或更新确认，避免引入另一道手动操作。
            if (requestContactsOnStart && !automaticRecovery && !updateRecovery) {
                waitingForContactsPrompt = true
                requestContactsIfNeeded {
                    waitingForContactsPrompt = false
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
        if (!automaticRecovery && !updateRecovery && !waitingForContactsPrompt) onHomeForeground()
    }

    /** 首页每次恢复前台时调用；首次启动等待通讯录权限说明关闭，开机自动恢复不打断用户。 */
    protected open fun onHomeForeground() = Unit

    /** 通讯录未授权时先说明用途再申请；弹框关闭后执行 [then]。 */
    private fun requestContactsIfNeeded(then: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS)
            == PackageManager.PERMISSION_GRANTED || isFinishing) {
            then()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.perm_call_title)
            .setMessage(R.string.perm_call_message)
            .setPositiveButton(R.string.perm_mic_grant) { _, _ ->
                contactsPermission.launch(Manifest.permission.READ_CONTACTS)
            }
            .setNegativeButton(R.string.perm_mic_later, null)
            .setOnDismissListener { then() }
            .show()
    }

    protected open fun refresh() = Unit
}


