package com.fuji.foundation.service

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import timber.log.Timber
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * 前台常驻服务的启停与保活调度（迁移自 DuShan KeepaliveManager / AutostartManager）。
 *
 * - [start] 记录"活跃会话"及 Service 类名，并调度 WorkManager(15min) + 闹钟(5min) 双通道巡检
 * - 巡检 / 开机 / 应用升级时，若会话仍活跃而 Service 未运行，则自动拉起
 * - [stop] 结束会话并取消巡检
 *
 * Service 类名持久化在 SharedPreferences 中，进程被杀后也能由巡检直接拉起，无需 Application 额外注册。
 */
object KeepAlive {
    internal const val ACTION_START = "com.fuji.foundation.action.KEEPALIVE_START"
    internal const val ACTION_STOP = "com.fuji.foundation.action.KEEPALIVE_STOP"
    internal const val EXTRA_SOURCE = "com.fuji.foundation.extra.SOURCE"

    const val SOURCE_MANUAL = "manual"
    const val SOURCE_BOOT = "boot"
    const val SOURCE_PACKAGE_REPLACED = "package_replaced"
    const val SOURCE_WORKER = "worker"
    const val SOURCE_ALARM = "alarm"
    const val SOURCE_SYSTEM_RESTART = "system_restart"

    private const val PREFS_NAME = "foundation_keepalive"
    private const val KEY_ACTIVE = "active"
    private const val KEY_SERVICE_CLASS = "service_class"
    private const val KEY_RESTORE_ON_BOOT = "restore_on_boot"

    private const val WORK_NAME = "foundation_keepalive_worker"
    private const val ALARM_REQUEST_CODE = 0x4b41
    private const val ALARM_INTERVAL_MS = 5 * 60 * 1000L
    private const val ALARM_WINDOW_MS = 60_000L

    private val runningServices = Collections.synchronizedSet(mutableSetOf<String>())

    /** 启动常驻服务并开启保活。 */
    fun start(
        context: Context,
        serviceClass: Class<out KeepAliveService>,
        source: String = SOURCE_MANUAL,
    ): Boolean {
        prefs(context).edit()
            .putBoolean(KEY_ACTIVE, true)
            .putString(KEY_SERVICE_CLASS, serviceClass.name)
            .apply()
        schedule(context)
        return launch(context, serviceClass, source)
    }

    /** 停止常驻服务并取消保活。 */
    fun stop(context: Context, serviceClass: Class<out KeepAliveService>) {
        prefs(context).edit().putBoolean(KEY_ACTIVE, false).apply()
        cancel(context)
        if (!isRunning(context, serviceClass)) {
            return
        }
        val intent = Intent(context, serviceClass).setAction(ACTION_STOP)
        try {
            context.startService(intent)
        } catch (t: Throwable) {
            Timber.w(t, "Failed to send stop command, fallback to stopService")
            context.stopService(Intent(context, serviceClass))
        }
    }

    /** 是否处于活跃会话（用户启动后未主动停止）。 */
    fun isActive(context: Context): Boolean = prefs(context).getBoolean(KEY_ACTIVE, false)

    /** 开机 / 升级后是否自动恢复，默认开启。 */
    fun isRestoreOnBootEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_RESTORE_ON_BOOT, true)

    fun setRestoreOnBootEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_RESTORE_ON_BOOT, enabled).apply()
    }

    fun isRunning(context: Context, serviceClass: Class<out KeepAliveService>): Boolean {
        if (runningServices.contains(serviceClass.name)) {
            return true
        }
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        // getRunningServices 对自身应用的 Service 仍然有效
        @Suppress("DEPRECATION")
        return manager.getRunningServices(Int.MAX_VALUE)
            .any { it.service.packageName == context.packageName && it.service.className == serviceClass.name }
    }

    /**
     * 会话活跃但服务未运行时拉起服务。供开机广播、巡检、宿主冷启动时调用。
     * @return 是否发起了启动
     */
    fun restoreIfNeeded(context: Context, source: String): Boolean {
        if (!isActive(context)) {
            Timber.d("KeepAlive restore skipped: inactive (%s)", source)
            return false
        }
        val serviceClass = savedServiceClass(context) ?: return false
        // Worker 可能先于开机广播启动服务；仍需转发真实开机来源，让宿主完成本次开机恢复。
        // 其余巡检继续幂等早退，不用 start()，避免把已停止的会话重新置为活跃。
        if (isRunning(context, serviceClass) && source != SOURCE_BOOT) {
            Timber.d("KeepAlive restore skipped: already running (%s)", source)
            return false
        }
        Timber.i("KeepAlive restoring %s (%s)", serviceClass.simpleName, source)
        return launch(context, serviceClass, source)
    }

    /** 活跃时确保巡检已调度，否则取消。 */
    fun ensureScheduledIfActive(context: Context) {
        if (isActive(context)) schedule(context) else cancel(context)
    }

    internal fun markRunning(serviceClass: Class<*>, running: Boolean) {
        if (running) runningServices.add(serviceClass.name) else runningServices.remove(serviceClass.name)
    }

    internal fun scheduleNextAlarmIfActive(context: Context) {
        if (isActive(context)) scheduleAlarm(context)
    }

    private fun launch(context: Context, serviceClass: Class<out KeepAliveService>, source: String): Boolean {
        val intent = Intent(context, serviceClass)
            .setAction(ACTION_START)
            .putExtra(EXTRA_SOURCE, source)
        return try {
            ContextCompat.startForegroundService(context, intent)
            true
        } catch (t: Throwable) {
            // Android 12+ 后台启动前台服务受限（ForegroundServiceStartNotAllowedException），
            // 开机广播 / 精确闹钟 / 已忽略电池优化 时豁免；其余场景等待下一次巡检。
            Timber.w(t, "Failed to start %s (%s)", serviceClass.simpleName, source)
            false
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun savedServiceClass(context: Context): Class<out KeepAliveService>? {
        val name = prefs(context).getString(KEY_SERVICE_CLASS, null) ?: return null
        return try {
            val cls = Class.forName(name)
            if (KeepAliveService::class.java.isAssignableFrom(cls)) cls as Class<out KeepAliveService> else null
        } catch (t: ClassNotFoundException) {
            Timber.w(t, "Saved keepalive service class not found: %s", name)
            null
        }
    }

    private fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<KeepAliveWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
        scheduleAlarm(context)
    }

    private fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarmManager.cancel(alarmIntent(context))
    }

    private fun scheduleAlarm(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val triggerAt = System.currentTimeMillis() + ALARM_INTERVAL_MS
        val pendingIntent = alarmIntent(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
            alarmManager.setWindow(AlarmManager.RTC_WAKEUP, triggerAt, ALARM_WINDOW_MS, pendingIntent)
            Timber.d("Exact alarm not permitted; using windowed alarm")
            return
        }
        alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
    }

    private fun alarmIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            Intent(context, KeepAliveAlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}

