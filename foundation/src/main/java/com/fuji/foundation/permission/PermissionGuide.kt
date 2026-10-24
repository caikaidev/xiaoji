package com.fuji.foundation.permission

import android.Manifest
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.fuji.foundation.R
import timber.log.Timber

/**
 * App 启动后逐项检查后台运行所需权限，并弹窗引导用户去设置。
 *
 * 用法（通常在启动页 onCreate 中）：
 * ```
 * PermissionGuide(this).start()
 * ```
 *
 * 规则：
 *  - DENIED：弹窗引导；从设置页返回后重新检测，仍未开启则继续下一项（下次启动再提醒）
 *  - UNKNOWN（系统无查询接口，如多数 ROM 的自启动）：引导后询问用户是否已开启，
 *    用户点"已开启"后记住，不再提醒
 *  - 通知权限在 Android 13+ 先走运行时申请，被永久拒绝后再跳设置页
 */
class PermissionGuide(
    private val activity: ComponentActivity,
    private val permissions: List<BackgroundPermission> = BackgroundPermission.entries,
    private val onFinished: (Map<BackgroundPermission, PermissionState>) -> Unit = {},
) : DefaultLifecycleObserver {

    private val queue = ArrayDeque<BackgroundPermission>()
    private var current: BackgroundPermission? = null
    private var awaitingReturn = false
    private var started = false
    private var dialog: AlertDialog? = null
    private var notificationLauncher: ActivityResultLauncher<String>? = null

    fun start() {
        if (started) return
        started = true
        queue.clear()
        queue.addAll(missing(activity, permissions))
        if (queue.isEmpty()) {
            finish()
            return
        }
        Timber.i("PermissionGuide: missing %s", queue)
        activity.lifecycle.addObserver(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && BackgroundPermission.NOTIFICATION in queue) {
            notificationLauncher = activity.activityResultRegistry.register(
                KEY_NOTIFICATION_REQUEST,
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                Timber.i("Notification permission granted=%s", granted)
                showNext()
            }
        }
        showNext()
    }

    override fun onResume(owner: LifecycleOwner) {
        if (!awaitingReturn) return
        awaitingReturn = false
        val permission = current ?: return showNext()
        when (BackgroundPermissions.check(activity, permission)) {
            PermissionState.UNKNOWN -> showConfirmDialog(permission)
            else -> showNext()
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        dialog?.dismiss()
        dialog = null
        notificationLauncher?.unregister()
        notificationLauncher = null
        owner.lifecycle.removeObserver(this)
    }

    private fun showNext() {
        if (activity.isFinishing || activity.isDestroyed) return
        val permission = queue.removeFirstOrNull()
        current = permission
        if (permission == null) {
            finish()
            return
        }
        if (!needsPrompt(activity, permission)) {
            showNext()
            return
        }
        val texts = texts(permission)
        val builder = AlertDialog.Builder(activity)
            .setTitle(texts.first)
            .setMessage(texts.second)
            .setCancelable(false)
            .setPositiveButton(R.string.foundation_perm_go_settings) { _, _ -> request(permission) }
            .setNegativeButton(R.string.foundation_perm_later) { _, _ -> showNext() }
        if (BackgroundPermissions.check(activity, permission) == PermissionState.UNKNOWN) {
            builder.setNeutralButton(R.string.foundation_perm_confirmed) { _, _ ->
                markConfirmed(activity, permission)
                showNext()
            }
        }
        dialog = builder.show()
    }

    private fun showConfirmDialog(permission: BackgroundPermission) {
        if (activity.isFinishing || activity.isDestroyed) return
        dialog = AlertDialog.Builder(activity)
            .setTitle(texts(permission).first)
            .setMessage(texts(permission).second)
            .setCancelable(false)
            .setPositiveButton(R.string.foundation_perm_confirmed) { _, _ ->
                markConfirmed(activity, permission)
                showNext()
            }
            .setNegativeButton(R.string.foundation_perm_later) { _, _ -> showNext() }
            .show()
    }

    private fun request(permission: BackgroundPermission) {
        val launcher = notificationLauncher
        if (permission == BackgroundPermission.NOTIFICATION &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            launcher != null &&
            canAskNotificationAtRuntime()
        ) {
            prefs(activity).edit().putBoolean(KEY_NOTIFICATION_ASKED, true).apply()
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        if (BackgroundPermissions.openSettings(activity, permission)) {
            awaitingReturn = true
        } else {
            Toast.makeText(activity, R.string.foundation_perm_open_failed, Toast.LENGTH_LONG).show()
            showNext()
        }
    }

    /** 首次申请，或用户拒绝过但系统仍允许再次弹窗时，走运行时申请；否则跳设置页。 */
    private fun canAskNotificationAtRuntime(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val askedBefore = prefs(activity).getBoolean(KEY_NOTIFICATION_ASKED, false)
        return !askedBefore ||
            activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun finish() {
        current = null
        dialog = null
        notificationLauncher?.unregister()
        notificationLauncher = null
        activity.lifecycle.removeObserver(this)
        started = false
        onFinished(BackgroundPermissions.checkAll(activity).filterKeys { it in permissions })
    }

    private fun texts(permission: BackgroundPermission): Pair<Int, Int> = when (permission) {
        BackgroundPermission.NOTIFICATION ->
            R.string.foundation_perm_notification_title to R.string.foundation_perm_notification_message
        BackgroundPermission.BATTERY_OPTIMIZATION ->
            R.string.foundation_perm_battery_title to R.string.foundation_perm_battery_message
        BackgroundPermission.BACKGROUND_POWER ->
            R.string.foundation_perm_power_title to R.string.foundation_perm_power_message
        BackgroundPermission.AUTO_START ->
            R.string.foundation_perm_autostart_title to R.string.foundation_perm_autostart_message
        BackgroundPermission.OVERLAY ->
            R.string.foundation_perm_overlay_title to R.string.foundation_perm_overlay_message
        BackgroundPermission.BACKGROUND_POPUP ->
            R.string.foundation_perm_popup_title to R.string.foundation_perm_popup_message
        BackgroundPermission.LOCK_SCREEN ->
            R.string.foundation_perm_lockscreen_title to R.string.foundation_perm_lockscreen_message
    }

    companion object {
        private const val PREFS_NAME = "foundation_permission"
        private const val KEY_NOTIFICATION_ASKED = "notification_asked"
        private const val KEY_NOTIFICATION_REQUEST = "foundation_notification_request"

        /** 需要提醒的权限：明确未授予，或无法检测且用户尚未确认过。 */
        fun missing(
            context: Context,
            permissions: List<BackgroundPermission> = BackgroundPermission.entries,
        ): List<BackgroundPermission> = permissions.filter { needsPrompt(context, it) }

        fun needsPrompt(context: Context, permission: BackgroundPermission): Boolean =
            when (BackgroundPermissions.check(context, permission)) {
                PermissionState.GRANTED -> false
                PermissionState.DENIED -> true
                PermissionState.UNKNOWN -> !isConfirmed(context, permission)
            }

        fun isConfirmed(context: Context, permission: BackgroundPermission): Boolean =
            prefs(context).getBoolean("confirmed_${permission.name}", false)

        /** 用户手动确认已开启（针对无法检测的项）。 */
        fun markConfirmed(context: Context, permission: BackgroundPermission) {
            prefs(context).edit().putBoolean("confirmed_${permission.name}", true).apply()
        }

        /** 仅重查指定项目，不影响其他权限的确认记录。 */
        fun resetConfirmation(context: Context, permission: BackgroundPermission) {
            prefs(context).edit().remove("confirmed_${permission.name}").apply()
        }

        /** 清除手动确认记录，例如在设置页提供"重新检查权限"入口时调用。 */
        fun resetConfirmations(context: Context) {
            val prefs = prefs(context)
            val editor = prefs.edit()
            prefs.all.keys.filter { it.startsWith("confirmed_") }.forEach(editor::remove)
            editor.apply()
        }

        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
