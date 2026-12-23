package com.fuji.xiaoji.permission

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import com.fuji.foundation.permission.BackgroundPermission
import com.fuji.foundation.permission.PlatformPermissionInitializer
import com.fuji.foundation.permission.PlatformPermissions
import com.fuji.foundation.permission.checklist.ChecklistPolicy
import com.fuji.foundation.permission.checklist.ChecklistState
import com.fuji.foundation.permission.PlatformRuntimePermission
import com.fuji.foundation.permission.checklist.PermissionAccess
import com.fuji.foundation.permission.checklist.PermissionChecklist
import com.fuji.foundation.permission.checklist.PermissionRequirement
import com.fuji.foundation.service.KeepAlive
import com.fuji.foundation.service.KeepAliveNotification
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.location.LocationSamplingService
import com.fuji.xiaoji.service.XiaojiService
import com.fuji.xiaoji.voice.VoiceController
import java.util.concurrent.atomic.AtomicReference
import timber.log.Timber

/** 启动权限的唯一配置入口；列表顺序即展示顺序，默认全部必需。 */
object StartupPermissions {
    val requirements = buildList {
        add(PermissionRequirement("microphone", "麦克风", "用于语音唤醒、听写和语音指令。请选择使用应用时允许。",
            PermissionAccess.Runtime(Manifest.permission.RECORD_AUDIO)))
        add(PermissionRequirement("call_phone", "拨打电话", "用于在收到业务服务器的拨号指令后直接拨打指定号码。",
            PermissionAccess.Runtime(Manifest.permission.CALL_PHONE), required = false))
        add(PermissionRequirement("phone_state", "读取电话状态", "用于识别手机本机蜂窝来电，并自动播报和监听；拒绝后不影响普通语音唤醒。",
            PermissionAccess.Runtime(Manifest.permission.READ_PHONE_STATE), required = false))
        add(PermissionRequirement("phone_answer", "接听电话", "听到明确“接听”指令后，直接使用系统电话接口接听；不依赖服务器。",
            PermissionAccess.Runtime(Manifest.permission.ANSWER_PHONE_CALLS), required = false))
        add(PermissionRequirement("incoming_number", "读取来电号码", "用于尝试识别当前是谁来电，需授权读取通话记录。不会读取历史通话记录；授权后可能仍无法从部分系统获取号码。",
            PermissionAccess.Runtime(Manifest.permission.READ_CALL_LOG), required = false))
        add(PermissionRequirement("contacts", "读取联系人", "将来电号码匹配为本机通讯录里的姓名并播报；不上传号码或整份通讯录。",
            PermissionAccess.Runtime(Manifest.permission.READ_CONTACTS), required = false))
        if (BuildConfig.LOCATION_UPLOAD_ENABLED) {
            add(PermissionRequirement("location", "行车定位", "允许后，常驻服务每 5 秒采集经纬度和速度并上传至业务服务器，断网时保存在本机等待补传。建议选择精确位置，以获取 GPS 车速。",
                PermissionAccess.Runtime(Manifest.permission.ACCESS_COARSE_LOCATION,
                    additionalPermissions = listOf(Manifest.permission.ACCESS_FINE_LOCATION)), required = false))
        }
        add(PermissionRequirement("notification", "允许通知", "展示语音运行状态；开机自动恢复失败时，可点击通知打开小集。请开启通知总开关和常驻服务通知。",
            PermissionAccess.Background(BackgroundPermission.NOTIFICATION, listOf(KeepAliveNotification.CHANNEL_ID))))
        add(PermissionRequirement("battery_optimization", "忽略系统电池优化", "减少系统省电策略对后台运行的影响，此设置与厂商后台高耗电分开。",
            PermissionAccess.Background(BackgroundPermission.BATTERY_OPTIMIZATION)))
        add(PermissionRequirement("background_power", "允许后台高耗电／后台运行", "在应用电池设置中允许持续后台运行或选择不限制。若没有独立开关，请核对系统后台限制后确认。",
            PermissionAccess.Background(BackgroundPermission.BACKGROUND_POWER)))
        add(PermissionRequirement("overlay", "显示在其他应用上层", "用于在其他应用上显示小集的恢复提示。请允许悬浮窗。",
            PermissionAccess.Background(BackgroundPermission.OVERLAY)))
        add(PermissionRequirement("background_popup", "允许后台弹出界面", "用于开机后自动打开小集恢复语音，以及后台唤醒后显示界面。部分系统需要在权限管理中单独开启。",
            PermissionAccess.Background(BackgroundPermission.BACKGROUND_POPUP)))
        add(PermissionRequirement("auto_start", "允许自启动", "完成授权后，重启时先尝试自动打开小集恢复语音，失败再提示。请允许小集自启动；没有独立开关时核对后台运行设置后确认。",
            PermissionAccess.Background(BackgroundPermission.AUTO_START)))
        add(PermissionRequirement("lock_screen", "允许锁屏显示", "用于锁屏时展示恢复或唤醒界面。小米、vivo 等系统可能需要单独开启。",
            PermissionAccess.Background(BackgroundPermission.LOCK_SCREEN)))
    }.also(PermissionChecklist::validate)

    /** 仅在 Application 初始化阶段调用，ready/requireReady 始终只负责现有门禁。 */
    fun initializePlatformPermissions(context: Context) = PlatformPermissionInitializer.initialize(
        context,
        requirements.flatMap { item ->
            val access = item.access as? PermissionAccess.Runtime ?: return@flatMap emptyList()
            (listOf(access.permission) + access.additionalPermissions).map { permission ->
                PlatformRuntimePermission(permission, access.minSdk,
                    restricted = permission == Manifest.permission.READ_CALL_LOG)
            }
        } + PlatformRuntimePermission(Manifest.permission.POST_NOTIFICATIONS, minSdk = 33),
    )

    private val vendorChecks = setOf("background_power", "background_popup", "auto_start", "lock_screen")

    internal fun startupItems(managed: Boolean, state: (PermissionRequirement) -> ChecklistState): List<PermissionRequirement> {
        if (!managed) return requirements
        return requirements.filter { item ->
            item.required && (item.id !in vendorChecks || state(item) != ChecklistState.UNKNOWN)
        }
    }

    fun startupItems(context: Context) = startupItems(
        PlatformPermissions.granted(context, PlatformPermissions.GRANT_RUNTIME),
    ) { PermissionChecklist.state(context, it) }

    private val lastGateSummary = AtomicReference<String>()

    fun ready(context: Context): Boolean {
        val items = startupItems(context)
        val states = items.associateWith { PermissionChecklist.state(context, it) }
        val ready = ChecklistPolicy.canContinue(states.map { (item, state) -> item.required to state })
        val blockers = states.filter { (item, state) -> item.required && !state.complete }
            .map { (item, state) -> "${item.id}=$state" }
        val skipped = vendorChecks - items.map { it.id }.toSet()
        val summary = "ready=$ready blocked=$blockers skippedUnknownVendor=$skipped"
        if (lastGateSummary.getAndSet(summary) != summary) {
            Timber.tag("PlatformPermissions").i("event=startup_gate %s", summary)
        }
        return ready
    }

    /** 不保留可回退的业务页面；权限补齐后统一重新进入首页。 */
    fun requireReady(activity: Activity): Boolean {
        if (ready(activity)) return true
        VoiceController.stop()
        LocationSamplingService.stop(activity)
        KeepAlive.stop(activity, XiaojiService::class.java)
        activity.startActivity(Intent(activity, StartupPermissionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        activity.finish()
        return false
    }
}

