package com.fuji.foundation.permission

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import timber.log.Timber

/** 保证应用后台常驻需要检查的权限项。 */
enum class BackgroundPermission {
    /** 通知权限（Android 13+ 运行时权限），前台服务通知依赖它展示。 */
    NOTIFICATION,

    /** Android 标准电池优化豁免，不代表厂商后台高耗电开关。 */
    BATTERY_OPTIMIZATION,

    /** 后台高耗电 / 持续运行；厂商开关没有统一查询接口。 */
    BACKGROUND_POWER,

    /** 国产 ROM 的"自启动 / 关联启动"。 */
    AUTO_START,

    /** 悬浮窗 / 显示在其他应用上层（SYSTEM_ALERT_WINDOW），也能豁免 Android 10+ 的后台启动页面限制。 */
    OVERLAY,

    /** 后台弹出页面（MIUI "后台弹出界面"、vivo "后台弹出界面"，其余 ROM 对应"悬浮窗"）。 */
    BACKGROUND_POPUP,

    /** 锁屏显示（MIUI、vivo 单独的一项权限，未开启时锁屏状态下弹不出页面；其余 ROM 无此项）。 */
    LOCK_SCREEN,
}

enum class PermissionState {
    GRANTED,
    DENIED,

    /** 系统未提供查询接口（如多数 ROM 的自启动），只能引导用户手动确认。 */
    UNKNOWN,
}

/**
 * 后台运行相关权限的检测与设置页跳转。
 */
object BackgroundPermissions {

    // MIUI 私有 AppOps
    private const val MIUI_OP_AUTO_START = 10008
    private const val MIUI_OP_SHOW_WHEN_LOCKED = 10020
    private const val MIUI_OP_BACKGROUND_START_ACTIVITY = 10021

    private const val VIVO_PERMISSION_PROVIDER = "content://com.vivo.permissionmanager.provider.permission"

    fun check(context: Context, permission: BackgroundPermission): PermissionState = when (permission) {
        BackgroundPermission.NOTIFICATION -> checkNotification(context)
        BackgroundPermission.BATTERY_OPTIMIZATION -> checkBatteryOptimization(context)
        BackgroundPermission.BACKGROUND_POWER -> checkBackgroundPower(context)
        BackgroundPermission.AUTO_START -> checkAutoStart(context)
        BackgroundPermission.OVERLAY -> checkOverlay(context)
        BackgroundPermission.BACKGROUND_POPUP -> checkBackgroundPopup(context)
        BackgroundPermission.LOCK_SCREEN -> checkLockScreen(context)
    }

    fun checkAll(context: Context): Map<BackgroundPermission, PermissionState> =
        BackgroundPermission.entries.associateWith { check(context, it) }

    /**
     * 构造可跳转的设置页 Intent 候选列表（按优先级），由调用方依次尝试。
     * [BackgroundPermission.NOTIFICATION] 在 Android 13+ 应优先走运行时权限申请，见 [PermissionGuide]。
     */
    @SuppressLint("BatteryLife")
    fun settingsIntents(context: Context, permission: BackgroundPermission): List<Intent> {
        val pkg = context.packageName
        val list = when (permission) {
            BackgroundPermission.NOTIFICATION -> listOf(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, pkg)
            )
            BackgroundPermission.BATTERY_OPTIMIZATION -> listOf(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
                // 部分设备只支持列表页（DuShan 线上设备即如此）
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            )
            // 从应用详情进入电池 / 耗电管理，避免依赖版本易变的厂商私有 Activity。
            BackgroundPermission.BACKGROUND_POWER -> listOf(appDetailsIntent(pkg))
            BackgroundPermission.AUTO_START -> autoStartIntents(pkg)
            BackgroundPermission.OVERLAY -> listOf(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$pkg")),
            )
            BackgroundPermission.BACKGROUND_POPUP -> backgroundPopupIntents(pkg)
            BackgroundPermission.LOCK_SCREEN -> romPermissionIntents(pkg)
        }
        return list.map { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) } + appDetailsIntent(pkg)
    }

    /** 依次尝试跳转设置页，返回是否成功打开。 */
    fun openSettings(context: Context, permission: BackgroundPermission): Boolean {
        for (intent in settingsIntents(context, permission)) {
            try {
                context.startActivity(intent)
                Timber.d("Opened settings for %s: %s", permission, intent.component ?: intent.action)
                return true
            } catch (t: Throwable) {
                // ActivityNotFoundException / SecurityException：换下一个候选
                Timber.v("Settings intent unavailable: %s (%s)", intent.component ?: intent.action, t.javaClass.simpleName)
            }
        }
        return false
    }

    private fun checkNotification(context: Context): PermissionState {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return PermissionState.DENIED
        }
        return if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            PermissionState.GRANTED
        } else {
            PermissionState.DENIED
        }
    }

    private fun checkBatteryOptimization(context: Context): PermissionState {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return if (pm.isIgnoringBatteryOptimizations(context.packageName)) {
            PermissionState.GRANTED
        } else {
            PermissionState.DENIED
        }
    }

    /** 未被 Android 限制，不等于厂商已允许后台高耗电，仍需用户确认。 */
    private fun checkBackgroundPower(context: Context): PermissionState = try {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && manager?.isBackgroundRestricted == true) {
            PermissionState.DENIED
        } else {
            PermissionState.UNKNOWN
        }
    } catch (e: RuntimeException) {
        Timber.d(e, "Background power check unavailable")
        PermissionState.UNKNOWN
    }

    private fun checkAutoStart(context: Context): PermissionState = when (Rom.current) {
        Rom.XIAOMI -> miuiOp(context, MIUI_OP_AUTO_START)
        Rom.VIVO -> vivoState(context, "bg_start_up_apps")
        else -> PermissionState.UNKNOWN
    }

    private fun checkBackgroundPopup(context: Context): PermissionState {
        val romState = when (Rom.current) {
            Rom.XIAOMI -> miuiOp(context, MIUI_OP_BACKGROUND_START_ACTIVITY)
            Rom.VIVO -> vivoState(context, "start_bg_activity")
            else -> PermissionState.UNKNOWN
        }
        if (romState != PermissionState.UNKNOWN) {
            return romState
        }
        // 厂商查询失败不能用悬浮窗权限冒充后台弹出界面授权。
        if (Rom.current == Rom.XIAOMI || Rom.current == Rom.VIVO) return PermissionState.UNKNOWN
        // 车机平台签名可以直接获得后台启动权限，不依赖预装位置或系统共享 UID。
        // 该证明不覆盖上面的厂商私有开关，也不意味着厂商自启动已经允许。
        if (PlatformPermissions.granted(context, PlatformPermissions.START_BACKGROUND_ACTIVITY)) {
            return PermissionState.GRANTED
        }
        // 原生 Android 10+：持有悬浮窗权限即可豁免后台启动 Activity 限制
        return if (Settings.canDrawOverlays(context)) PermissionState.GRANTED else PermissionState.DENIED
    }

    private fun checkOverlay(context: Context): PermissionState =
        if (Settings.canDrawOverlays(context)) PermissionState.GRANTED else PermissionState.DENIED

    private fun checkLockScreen(context: Context): PermissionState = when (Rom.current) {
        Rom.XIAOMI -> miuiOp(context, MIUI_OP_SHOW_WHEN_LOCKED)
        Rom.VIVO -> vivoState(context, "control_locked_screen_action")
        // 原生 Android 及其余 ROM 没有单独的锁屏显示权限，Activity 设置 showWhenLocked 即可
        else -> PermissionState.GRANTED
    }

    /** 通过反射查询 MIUI 私有 AppOps，失败返回 UNKNOWN。 */
    private fun miuiOp(context: Context, op: Int): PermissionState = try {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val method = AppOpsManager::class.java.getMethod(
            "checkOpNoThrow",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java
        )
        val mode = method.invoke(ops, op, Process.myUid(), context.packageName) as Int
        if (mode == AppOpsManager.MODE_ALLOWED) PermissionState.GRANTED else PermissionState.DENIED
    } catch (t: Throwable) {
        Timber.d(t, "MIUI op %d check failed", op)
        PermissionState.UNKNOWN
    }

    /** vivo 权限管家 ContentProvider：currentstate == 0 表示允许。 */
    private fun vivoState(context: Context, table: String): PermissionState = try {
        context.contentResolver.query(
            Uri.parse("$VIVO_PERMISSION_PROVIDER/$table"),
            null,
            "pkgname = ?",
            arrayOf(context.packageName),
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex("currentstate")
                if (index < 0) PermissionState.UNKNOWN
                else if (cursor.getInt(index) == 0) PermissionState.GRANTED
                else PermissionState.DENIED
            } else {
                PermissionState.UNKNOWN
            }
        } ?: PermissionState.UNKNOWN
    } catch (t: Throwable) {
        Timber.d(t, "vivo permission query failed: %s", table)
        PermissionState.UNKNOWN
    }

    private fun autoStartIntents(pkg: String): List<Intent> {
        val components = when (Rom.current) {
            Rom.XIAOMI -> listOf(
                "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
            )
            Rom.HUAWEI -> listOf(
                "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
            )
            Rom.HONOR -> listOf(
                "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            )
            Rom.OPPO, Rom.ONEPLUS -> listOf(
                "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
                "com.oplus.safecenter" to "com.oplus.safecenter.permission.startup.StartupAppListActivity",
                "com.oneplus.security" to "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
            )
            Rom.VIVO -> listOf(
                "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
            )
            Rom.MEIZU -> listOf(
                "com.meizu.safe" to "com.meizu.safe.permission.SmartBGActivity",
            )
            Rom.SAMSUNG -> listOf(
                "com.samsung.android.lool" to "com.samsung.android.sm.ui.battery.BatteryActivity",
            )
            Rom.OTHER -> emptyList()
        }
        return components.map { (p, c) ->
            Intent().setComponent(ComponentName(p, c)).putExtra("packageName", pkg)
        }
    }

    private fun backgroundPopupIntents(pkg: String): List<Intent> =
        romPermissionIntents(pkg) + Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$pkg"))

    /** MIUI / vivo 的应用单项权限页，"后台弹出界面"和"锁屏显示"都在这里。 */
    private fun romPermissionIntents(pkg: String): List<Intent> =
        when (Rom.current) {
            Rom.XIAOMI -> listOf(
                Intent("miui.intent.action.APP_PERM_EDITOR")
                    .setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                    .putExtra("extra_pkgname", pkg),
                Intent("miui.intent.action.APP_PERM_EDITOR")
                    .setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.AppPermissionsEditorActivity")
                    .putExtra("extra_pkgname", pkg),
            )
            Rom.VIVO -> listOf(
                Intent().setClassName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.SoftPermissionDetailActivity")
                    .putExtra("packagename", pkg),
            )
            else -> emptyList()
        }

    private fun appDetailsIntent(pkg: String): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

