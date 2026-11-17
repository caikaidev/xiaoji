package com.fuji.foundation.permission.checklist

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.fuji.foundation.permission.BackgroundPermission
import com.fuji.foundation.permission.BackgroundPermissions
import com.fuji.foundation.permission.PermissionState

sealed interface PermissionAccess {
    /** 以 permission 判定授权；系统要求成组申请时，一并请求 additionalPermissions。 */
    data class Runtime(
        val permission: String,
        val minSdk: Int = 23,
        val additionalPermissions: List<String> = emptyList(),
    ) : PermissionAccess
    data class Background(
        val permission: BackgroundPermission,
        val notificationChannels: List<String> = emptyList(),
    ) : PermissionAccess
}

/** 新增已支持类型的权限只需增加数据；运行时权限仍须在 Manifest 声明。 */
data class PermissionRequirement(
    val id: String,
    val title: String,
    val description: String,
    val access: PermissionAccess,
    val required: Boolean = true,
)

object PermissionChecklist {
    private const val PREFS = "foundation_permission_checklist"

    fun validate(items: List<PermissionRequirement>) {
        require(items.all { it.id.isNotBlank() }) { "权限 ID 不能为空" }
        require(items.map { it.id }.distinct().size == items.size) { "权限 ID 必须唯一" }
    }

    fun state(context: Context, item: PermissionRequirement): ChecklistState {
        val raw = when (val access = item.access) {
            is PermissionAccess.Runtime -> {
                if (Build.VERSION.SDK_INT < access.minSdk) return ChecklistState.NOT_APPLICABLE
                if (ContextCompat.checkSelfPermission(context, access.permission) == PackageManager.PERMISSION_GRANTED)
                    PermissionState.GRANTED else PermissionState.DENIED
            }
            is PermissionAccess.Background -> {
                val status = BackgroundPermissions.check(context, access.permission)
                if (status == PermissionState.GRANTED && access.permission == BackgroundPermission.NOTIFICATION) {
                    val manager = context.getSystemService(NotificationManager::class.java)
                    val blocked = access.notificationChannels.any { id ->
                        val channel = manager.getNotificationChannel(id)
                        channel?.importance == NotificationManager.IMPORTANCE_NONE ||
                            (Build.VERSION.SDK_INT >= 28 && channel?.group?.let {
                                manager.getNotificationChannelGroup(it)?.isBlocked
                            } == true)
                    }
                    if (blocked) PermissionState.DENIED else status
                } else status
            }
        }
        return when (raw) {
            PermissionState.GRANTED -> ChecklistState.GRANTED
            PermissionState.DENIED -> {
                // 曾经确认过，也不能覆盖后续检测到的拒绝。
                confirm(context, item, false)
                ChecklistState.DENIED
            }
            PermissionState.UNKNOWN -> if (prefs(context).getBoolean("confirmed_${item.id}", false))
                ChecklistState.CONFIRMED
                else if (prefs(context).getBoolean("deferred_${item.id}", false)) ChecklistState.DEFERRED
                else ChecklistState.UNKNOWN
        }
    }

    fun ready(context: Context, items: List<PermissionRequirement>): Boolean =
        ChecklistPolicy.canContinue(items.map { it.required to state(context, it) })

    fun confirm(context: Context, item: PermissionRequirement, confirmed: Boolean) {
        prefs(context).edit().putBoolean("confirmed_${item.id}", confirmed)
            .remove("deferred_${item.id}").apply()
    }

    /** 只记录用户选择稍后设置，绝不冒充已完成授权。 */
    fun defer(context: Context, item: PermissionRequirement) {
        if (state(context, item) == ChecklistState.UNKNOWN) {
            prefs(context).edit().putBoolean("deferred_${item.id}", true).apply()
        }
    }

    fun wasAsked(context: Context, permission: String): Boolean = prefs(context).getBoolean("asked_$permission", false)
    fun markAsked(context: Context, permission: String) {
        prefs(context).edit().putBoolean("asked_$permission", true).apply()
    }

    fun runtimePermission(item: PermissionRequirement): String? = when (val access = item.access) {
        is PermissionAccess.Runtime -> access.permission.takeIf { Build.VERSION.SDK_INT >= access.minSdk }
        is PermissionAccess.Background -> Manifest.permission.POST_NOTIFICATIONS.takeIf {
            access.permission == BackgroundPermission.NOTIFICATION && Build.VERSION.SDK_INT >= 33
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
