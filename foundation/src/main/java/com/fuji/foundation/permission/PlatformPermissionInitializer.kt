package com.fuji.foundation.permission

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.util.AtomicFile
import androidx.core.app.NotificationManagerCompat
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** 由宿主明确列出业务需要的权限，绝不遍历 Manifest 后给所有权限无差别授权。 */
data class PlatformRuntimePermission(
    val permission: String,
    val minSdk: Int = 23,
    val restricted: Boolean = false,
)

data class PlatformPermissionInitializationReport(
    val capabilities: PlatformCapabilities,
    val results: List<PermissionInitializationResult>,
    val notificationsEnabled: Boolean,
    val overlayAllowed: Boolean,
    val packageInstallAllowed: Boolean,
    val batteryOptimizationExempt: Boolean,
)

/**
 * 在 Application 的业务初始化和权限门禁之前显式调用。
 * 每个可管理项目只初始化一次；无能力的设备保留原来的手动授权流程。
 * 不更改系统 UID、全局隐私开关、定位总开关或厂商私有自启动配置。
 */
object PlatformPermissionInitializer {
    private const val TAG = "PlatformPermissions"
    private const val OP_OVERLAY = "android:system_alert_window"
    private const val OP_INSTALL_PACKAGES = "android:request_install_packages"

    @Synchronized
    fun initialize(
        context: Context,
        runtimePermissions: List<PlatformRuntimePermission>,
    ): PlatformPermissionInitializationReport = runCatching {
        initializeInternal(context, runtimePermissions)
    }.getOrElse { error ->
        // 厂商公开查询接口也可能抛异常；权限初始化不能阻断 Application 和手动引导。
        Timber.tag(TAG).w(error, "平台权限初始化失败，继续原有手动授权流程")
        PlatformPermissionInitializationReport(
            // 失败路径不再访问任何 ROM 查询接口；未证实的能力统一按不可用处理。
            capabilities = PlatformCapabilities(
                grantRuntime = false,
                allowRestricted = false,
                manageAppOps = false,
                devicePower = false,
                startBackgroundActivity = false,
                startBackgroundService = false,
                readTasks = false,
                manageTasks = false,
            ),
            results = listOf(PermissionInitializationResult("initialization",
                PermissionInitializationStatus.FAILED, null, error.javaClass.simpleName)),
            notificationsEnabled = false,
            overlayAllowed = false,
            packageInstallAllowed = false,
            batteryOptimizationExempt = false,
        )
    }

    private fun initializeInternal(
        context: Context,
        runtimePermissions: List<PlatformRuntimePermission>,
    ): PlatformPermissionInitializationReport {
        val app = context.applicationContext ?: context
        val capabilities = PlatformCapabilities.read(app)
        val results = runCatching {
            val declared = app.packageManager.getPackageInfo(app.packageName,
                PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSet()
            val adapter = SystemPermissionAdapter(app, capabilities)
            val actions = buildList {
                runtimePermissions.distinctBy { it.permission }.forEach { request ->
                    if (Build.VERSION.SDK_INT < request.minSdk) return@forEach
                    if (request.permission !in declared) {
                        Timber.tag(TAG).w("跳过未声明权限：%s", request.permission)
                        return@forEach
                    }
                    val info = runCatching {
                        app.packageManager.getPermissionInfo(request.permission, 0)
                    }.getOrElse {
                        Timber.tag(TAG).w("系统未提供运行时权限：%s (%s)", request.permission,
                            it.javaClass.simpleName)
                        return@forEach
                    }
                    if ((info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE)
                        != PermissionInfo.PROTECTION_DANGEROUS) {
                        Timber.tag(TAG).w("跳过非运行时权限：%s", request.permission)
                        return@forEach
                    }
                    if (request.restricted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        add(PermissionInitializationAction(
                            id = "restricted:${request.permission}",
                            canApply = capabilities.grantRuntime && capabilities.allowRestricted,
                            isGranted = {
                                PlatformPermissions.granted(app, request.permission) ||
                                    (capabilities.allowRestricted && adapter.isRestrictedAllowlisted(request.permission))
                            },
                            apply = { adapter.allowRestricted(request.permission) },
                            hasUserOrPolicyDecision = { adapter.hasUserOrPolicyDecision(request.permission) },
                        ))
                    }
                    add(PermissionInitializationAction(
                        id = "runtime:${request.permission}",
                        canApply = capabilities.grantRuntime,
                        isGranted = { PlatformPermissions.granted(app, request.permission) },
                        apply = { adapter.grantRuntime(request.permission) },
                        hasUserOrPolicyDecision = { adapter.hasUserOrPolicyDecision(request.permission) },
                    ))
                }
                if (Manifest.permission.SYSTEM_ALERT_WINDOW in declared) {
                    add(PermissionInitializationAction(
                        id = "special:overlay",
                        canApply = capabilities.manageAppOps,
                        isGranted = { Settings.canDrawOverlays(app) },
                        apply = { adapter.allowAppOp(OP_OVERLAY) },
                    ))
                }
                if (Manifest.permission.REQUEST_INSTALL_PACKAGES in declared) {
                    add(PermissionInitializationAction(
                        id = "special:package_install",
                        canApply = capabilities.manageAppOps,
                        isGranted = { app.packageManager.canRequestPackageInstalls() },
                        apply = { adapter.allowAppOp(OP_INSTALL_PACKAGES) },
                    ))
                }
                if (Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS in declared) {
                    add(PermissionInitializationAction(
                        id = "special:battery_optimization",
                        canApply = capabilities.devicePower && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
                        isGranted = { isBatteryExempt(app) },
                        apply = adapter::allowBatteryOptimization,
                    ))
                }
            }
            // noBackup 目录按当前应用用户隔离，卸载/清数据后重建，不随设备备份迁移。
            PermissionInitializationRunner(InitializationLedger(app)).run(actions)
        }.getOrElse { error ->
            Timber.tag(TAG).w(error, "平台权限初始化不可用，继续原有手动授权流程")
            emptyList()
        }
        val report = PlatformPermissionInitializationReport(
            capabilities = capabilities,
            results = results,
            notificationsEnabled = readBack("notification") {
                NotificationManagerCompat.from(app).areNotificationsEnabled()
            },
            overlayAllowed = readBack("overlay") { Settings.canDrawOverlays(app) },
            packageInstallAllowed = readBack("package_install") { app.packageManager.canRequestPackageInstalls() },
            batteryOptimizationExempt = readBack("battery_optimization") { isBatteryExempt(app) },
        )
        Timber.tag(TAG).i("平台能力 uid=%d sdk=%d %s", Process.myUid(), Build.VERSION.SDK_INT, capabilities)
        results.forEach { result ->
            Timber.tag(TAG).i("初始化 %s status=%s granted=%s detail=%s",
                result.id, result.status, result.granted, result.detail ?: "-")
        }
        Timber.tag(TAG).i("权限回读 notification=%s overlay=%s install=%s battery=%s；厂商自启动/后台高耗电仍按原有流程核验",
            report.notificationsEnabled, report.overlayAllowed, report.packageInstallAllowed,
            report.batteryOptimizationExempt)
        return report
    }

    private fun isBatteryExempt(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true

    private fun readBack(name: String, check: () -> Boolean): Boolean = runCatching(check).getOrElse {
        Timber.tag(TAG).w("权限回读不可用：%s (%s)", name, it.javaClass.simpleName)
        false
    }
}

/** 隐藏方法只在对应管理权限确实已授予后解析和调用，不能因构建类型或平台签名标记直接执行。 */
private class SystemPermissionAdapter(
    private val context: Context,
    private val capabilities: PlatformCapabilities,
) {
    private val manager get() = context.packageManager
    private val user get() = Process.myUserHandle()

    fun grantRuntime(permission: String) {
        check(capabilities.grantRuntime)
        PackageManager::class.java.getMethod("grantRuntimePermission",
            String::class.java, String::class.java, UserHandle::class.java)
            .call(manager, context.packageName, permission, user)
    }

    fun hasUserOrPolicyDecision(permission: String): Boolean {
        check(capabilities.grantRuntime)
        val flags = PackageManager::class.java.getMethod("getPermissionFlags",
            String::class.java, String::class.java, UserHandle::class.java)
            .call(manager, permission, context.packageName, user) as Int
        val protectedFlags = listOf("FLAG_PERMISSION_USER_SET", "FLAG_PERMISSION_USER_FIXED",
            "FLAG_PERMISSION_POLICY_FIXED", "FLAG_PERMISSION_SYSTEM_FIXED")
            .fold(0) { mask, name -> mask or PackageManager::class.java.getField(name).getInt(null) }
        return flags and protectedFlags != 0
    }

    fun isRestrictedAllowlisted(permission: String): Boolean {
        check(capabilities.allowRestricted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        return permission in manager.getWhitelistedRestrictedPermissions(context.packageName,
            PackageManager.FLAG_PERMISSION_WHITELIST_SYSTEM)
    }

    fun allowRestricted(permission: String) {
        check(capabilities.allowRestricted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        manager.addWhitelistedRestrictedPermission(context.packageName, permission,
            PackageManager.FLAG_PERMISSION_WHITELIST_SYSTEM)
    }

    fun allowAppOp(op: String) {
        check(capabilities.manageAppOps)
        val ops = context.getSystemService(AppOpsManager::class.java)
            ?: error("系统未提供 AppOps 接口")
        AppOpsManager::class.java.getMethod("setMode", String::class.java,
            Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType)
            .call(ops, op, Process.myUid(), context.packageName, AppOpsManager.MODE_ALLOWED)
    }

    fun allowBatteryOptimization() {
        check(capabilities.devicePower && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        val type = Class.forName("android.os.PowerExemptionManager")
        val manager = context.getSystemService(type)
            ?: error("系统未提供电源白名单接口")
        type.getMethod("addToPermanentAllowList", String::class.java)
            .call(manager, context.packageName)
    }

    private fun Method.call(receiver: Any, vararg args: Any): Any? = try {
        invoke(receiver, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }
}

/** 写前记录防止反复授权；记录损坏或写入失败时保留手动流程，不猜测已成功。 */
private class InitializationLedger(context: Context) : PermissionInitializationStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, "foundation_platform_permissions_v1"))
    private val handled: MutableSet<String> = try {
        val lines = file.readFully().toString(Charsets.UTF_8).lines()
        check(lines.firstOrNull() == "v1") { "权限初始化记录格式不匹配" }
        lines.drop(1).filter { it.isNotBlank() }.toMutableSet()
    } catch (error: FileNotFoundException) {
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) throw error
        mutableSetOf()
    }

    override fun wasHandled(id: String): Boolean = id in handled

    override fun markHandled(id: String): Boolean {
        if (!handled.add(id)) return true
        var stream: java.io.FileOutputStream? = null
        return try {
            stream = file.startWrite()
            stream.write(("v1\n" + handled.sorted().joinToString("\n")).toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
            true
        } catch (error: Exception) {
            file.failWrite(stream)
            handled.remove(id)
            false
        }
    }
}
