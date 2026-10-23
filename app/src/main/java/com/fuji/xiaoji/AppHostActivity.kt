package com.fuji.xiaoji

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.fuji.foundation.permission.PermissionGuide
import com.fuji.foundation.service.KeepAlive
import com.fuji.foundation.update.UpdateManager
import com.fuji.xiaoji.service.XiaojiService
import com.fuji.xiaoji.voice.VoiceController

/** 首页与设置页复用原有权限和前台语音恢复逻辑；只有首页调用启动流程。 */
abstract class AppHostActivity : AppCompatActivity() {

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            // 重新启动服务，让前台服务带上麦克风类型并开启语音
            KeepAlive.start(this, XiaojiService::class.java)
        } else if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            showMicSettingsDialog()
        }
        refresh()
        // 麦克风之后接着申请电话 / 通讯录
        requestCallIfNeeded()
    }

    /** 打电话指令用；拒绝了也不影响其他功能，打电话会降级为打开拨号盘。 */
    private val callPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refresh()
    }

    protected fun startHomeServices(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) {
            // 启动即拉起常驻服务；随后检查后台权限，权限引导结束后再静默检查更新，避免弹窗叠加
            KeepAlive.start(this, XiaojiService::class.java)
            // 后台权限引导结束后再申请麦克风，最后静默检查更新
            PermissionGuide(this) {
                refresh()
                requestMicIfNeeded {
                    // 已有麦克风权限时在这里申请电话权限；刚授权麦克风的在授权回调里申请
                    if (hasMicPermission()) {
                        requestCallIfNeeded { UpdateManager.checkAndPrompt(this) }
                    } else {
                        UpdateManager.checkAndPrompt(this)
                    }
                }
            }.start()
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        // 授权后返回、或服务曾在后台启动拿不到麦克风时，回到前台重新拉起语音
        val status = VoiceController.state.value.status
        if (hasMicPermission() && KeepAlive.isRunning(this, XiaojiService::class.java) &&
            status in setOf(VoiceController.Status.NO_PERMISSION, VoiceController.Status.NO_MIC_ACCESS)
        ) {
            KeepAlive.start(this, XiaojiService::class.java)
        }
    }

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** 缺麦克风权限时先说明用途再申请；已有权限直接执行 [then]。 */
    protected fun requestMicIfNeeded(then: () -> Unit = {}) {
        if (hasMicPermission()) {
            then()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.perm_mic_title)
            .setMessage(R.string.perm_mic_message)
            .setPositiveButton(R.string.perm_mic_grant) { _, _ -> micPermission.launch(Manifest.permission.RECORD_AUDIO) }
            .setNegativeButton(R.string.perm_mic_later, null)
            .setOnDismissListener { then() }
            .show()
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

    private fun showMicSettingsDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.perm_mic_title)
            .setMessage(R.string.perm_mic_denied)
            .setPositiveButton(R.string.perm_mic_open_settings) { _, _ ->
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                )
            }
            .setNegativeButton(R.string.perm_mic_later, null)
            .show()
    }

    protected open fun refresh() = Unit

    companion object {
        private val CALL_PERMISSIONS = listOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_CONTACTS)
    }
}
