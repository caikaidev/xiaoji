package com.fuji.foundation.permission

import android.content.Context
import android.content.pm.PackageManager
import timber.log.Timber

/** 平台能力按实际授权判断；预装位置、签名构建类型和系统 UID 都不能代替权限检查。 */
object PlatformPermissions {
    const val GRANT_RUNTIME = "android.permission.GRANT_RUNTIME_PERMISSIONS"
    const val ALLOW_RESTRICTED = "android.permission.WHITELIST_RESTRICTED_PERMISSIONS"
    const val MANAGE_APP_OPS = "android.permission.MANAGE_APP_OPS_MODES"
    const val DEVICE_POWER = "android.permission.DEVICE_POWER"
    const val START_BACKGROUND_ACTIVITY = "android.permission.START_ACTIVITIES_FROM_BACKGROUND"
    const val START_BACKGROUND_SERVICE = "android.permission.START_FOREGROUND_SERVICES_FROM_BACKGROUND"
    const val READ_TASKS = "android.permission.REAL_GET_TASKS"
    const val MANAGE_TASKS = "android.permission.MANAGE_ACTIVITY_TASKS"
    const val MODIFY_AUDIO_ROUTING = "android.permission.MODIFY_AUDIO_ROUTING"

    fun granted(context: Context, permission: String): Boolean = try {
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    } catch (error: RuntimeException) {
        Timber.tag("PlatformPermissions").w("能力检测不可用：%s (%s)", permission,
            error.javaClass.simpleName)
        false
    }
}

/** 只读快照。某项能力缺失时，不尝试反射调用它保护的系统管理接口。 */
data class PlatformCapabilities(
    val grantRuntime: Boolean,
    val allowRestricted: Boolean,
    val manageAppOps: Boolean,
    val devicePower: Boolean,
    val startBackgroundActivity: Boolean,
    val startBackgroundService: Boolean,
    val readTasks: Boolean,
    val manageTasks: Boolean,
) {
    companion object {
        fun read(context: Context) = PlatformCapabilities(
            grantRuntime = PlatformPermissions.granted(context, PlatformPermissions.GRANT_RUNTIME),
            allowRestricted = PlatformPermissions.granted(context, PlatformPermissions.ALLOW_RESTRICTED),
            manageAppOps = PlatformPermissions.granted(context, PlatformPermissions.MANAGE_APP_OPS),
            devicePower = PlatformPermissions.granted(context, PlatformPermissions.DEVICE_POWER),
            startBackgroundActivity = PlatformPermissions.granted(context, PlatformPermissions.START_BACKGROUND_ACTIVITY),
            startBackgroundService = PlatformPermissions.granted(context, PlatformPermissions.START_BACKGROUND_SERVICE),
            readTasks = PlatformPermissions.granted(context, PlatformPermissions.READ_TASKS),
            manageTasks = PlatformPermissions.granted(context, PlatformPermissions.MANAGE_TASKS),
        )
    }
}
