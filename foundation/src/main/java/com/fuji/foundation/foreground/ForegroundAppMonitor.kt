package com.fuji.foundation.foreground

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.Display
import com.fuji.foundation.permission.PlatformPermissions
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * 车机通过实际已授予的任务权限识别前台；普通手机经用户授予使用记录访问后做测试降级。
 * [latest] 仅供展示和日志，自动开页等决策必须调用 [current] 重新采样。
 */
object ForegroundAppMonitor {
    private const val USAGE_LOOKBACK_MS = 10 * 60 * 1000L
    private const val POLL_INTERVAL_MS = 1_000L
    private const val LISTENER_HEALTH_INTERVAL_MS = 30_000L
    private val sessionLock = Any()
    private val usageLock = Any()
    private val usageTracker = UsageForegroundTracker()
    private var usageCursor = 0L
    private var session: Session? = null

    private val samples = MutableStateFlow(unknown(Display.DEFAULT_DISPLAY, "not_started"))
    val snapshots = samples.asStateFlow()
    val latest: ForegroundAppSnapshot get() = samples.value

    /** 调用瞬间重新查询；不会在查询失败时返回上次缓存的组件。 */
    fun current(context: Context, displayId: Int = Display.DEFAULT_DISPLAY): ForegroundAppSnapshot {
        val app = context.applicationContext
        val sampledAt = SystemClock.elapsedRealtime()
        val result = runCatching {
            when {
                displayId < 0 -> unknown(displayId, "invalid_display", sampledAt)
                app.getSystemService(PowerManager::class.java)?.isInteractive == false ->
                    unknown(displayId, "screen_not_interactive", sampledAt)
                app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true ->
                    unknown(displayId, "keyguard_locked", sampledAt)
                else -> query(app, displayId, sampledAt)
            }
        }.getOrElse { unknown(displayId, "query_failed:${errorName(it)}", sampledAt) }
        publish(result)
        return result
    }

    /** 由宿主常驻服务管理生命周期，重复启动不会重复注册。 */
    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(sessionLock) {
            if (session != null) return
            val thread = HandlerThread("foreground-app-monitor").apply { start() }
            val next = Session(app, thread)
            session = next
            next.handler.post { next.begin() }
        }
    }

    fun stop() {
        val old = synchronized(sessionLock) {
            session?.also { it.active = false; session = null }
        } ?: return
        old.handler.removeCallbacksAndMessages(null)
        old.handler.post {
            old.release()
            old.thread.quitSafely()
        }
        synchronized(usageLock) { usageTracker.clear(); usageCursor = 0L }
        publish(unknown(Display.DEFAULT_DISPLAY, "stopped"))
    }

    private fun query(context: Context, displayId: Int, sampledAt: Long): ForegroundAppSnapshot {
        var systemFailure: String? = null
        var systemQuerySucceeded = false
        // 优先查询叶子任务，分屏根任务的 topActivity 未必就是焦点子任务的页面。
        if (granted(context, SystemTaskAccess.READ_TASKS)) {
            runCatching { SystemTaskAccess.running(context, displayId) }
                .onSuccess { task ->
                    systemQuerySucceeded = true
                    if (task != null) return task.snapshot(sampledAt, "system_tasks")
                }.onFailure { systemFailure = "tasks:${errorName(it)}" }
        }
        if (!systemQuerySucceeded && granted(context, SystemTaskAccess.MANAGE_TASKS)) {
            runCatching { SystemTaskAccess.focused(displayId) }
                .onSuccess { task ->
                    systemQuerySucceeded = true
                    if (task != null) return task.snapshot(sampledAt, "system_focused_task")
                }.onFailure { systemFailure = "focus:${errorName(it)}" }
        }
        // 已从系统确认没有唯一焦点时，不能再用历史使用记录覆盖这个结果。
        if (systemQuerySucceeded) return unknown(displayId, "no_focused_task", sampledAt)
        if (systemFailure != null) return unknown(displayId, systemFailure!!, sampledAt)
        if (displayId != Display.DEFAULT_DISPLAY) return unknown(displayId, "usage_display_unsupported", sampledAt)
        if (!hasUsageAccess(context)) return unknown(displayId, "foreground_permission_missing", sampledAt)
        return queryUsage(context, displayId, sampledAt)
    }

    private fun queryUsage(context: Context, displayId: Int, sampledAt: Long): ForegroundAppSnapshot =
        synchronized(usageLock) {
            val manager = context.getSystemService(UsageStatsManager::class.java)
                ?: return@synchronized unknown(displayId, "usage_service_unavailable", sampledAt)
            val now = System.currentTimeMillis()
            if (usageCursor == 0L || now < usageCursor || now - usageCursor > USAGE_LOOKBACK_MS) {
                usageTracker.clear()
                usageCursor = (now - USAGE_LOOKBACK_MS).coerceAtLeast(0L)
            }
            // 回看一秒覆盖使用记录异步落库；生命周期事件重放是幂等的。
            val events = manager.queryEvents((usageCursor - 1_000L).coerceAtLeast(0L), now + 1L)
                ?: return@synchronized unknown(displayId, "usage_events_unavailable", sampledAt)
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED ->
                        usageTracker.onResumed(event.packageName, event.className, event.timeStamp)
                    UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED ->
                        usageTracker.onPausedOrStopped(event.packageName, event.className)
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE, UsageEvents.Event.KEYGUARD_SHOWN,
                    UsageEvents.Event.DEVICE_SHUTDOWN -> usageTracker.clear()
                }
            }
            usageCursor = now
            val foreground = usageTracker.current()
                ?: return@synchronized unknown(displayId, "usage_no_unique_activity", sampledAt, "usage_events")
            ForegroundAppSnapshot(
                foreground.packageName, foreground.className, displayId, sampledAt,
                source = "usage_events", hasExactTaskData = false,
                observedAtWallTimeMs = foreground.resumedAt,
            )
        }

    @Suppress("DEPRECATION")
    private fun hasUsageAccess(context: Context): Boolean = runCatching {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return@runCatching false
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT &&
            granted(context, "android.permission.PACKAGE_USAGE_STATS")
    }.getOrDefault(false)

    private fun granted(context: Context, permission: String) =
        PlatformPermissions.granted(context, permission)

    private fun ForegroundTask.snapshot(sampledAt: Long, source: String) = ForegroundAppSnapshot(
        packageName, activityName, displayId, sampledAt, source,
        hasExactTaskData = true, taskId = taskId,
    )

    private fun unknown(
        displayId: Int, error: String, sampledAt: Long = SystemClock.elapsedRealtime(),
        source: String = "unavailable",
    ) = ForegroundAppSnapshot(null, null, displayId, sampledAt, source, error)

    private fun publish(snapshot: ForegroundAppSnapshot) {
        val previous = latest
        samples.value = snapshot
        if (previous.packageName != snapshot.packageName || previous.activityName != snapshot.activityName ||
            previous.displayId != snapshot.displayId || previous.taskId != snapshot.taskId || previous.source != snapshot.source ||
            previous.error != snapshot.error) {
            Timber.i("ForegroundApp source=%s package=%s activity=%s display=%s task=%s exact=%s error=%s",
                snapshot.source, snapshot.packageName, snapshot.activityName, snapshot.displayId,
                snapshot.taskId, snapshot.hasExactTaskData, snapshot.error)
        }
    }

    private fun errorName(error: Throwable): String =
        ((error as? InvocationTargetException)?.targetException ?: error).javaClass.simpleName

    private class Session(val app: Context, val thread: HandlerThread) {
        val handler = Handler(thread.looper)
        @Volatile var active = true
        private var registration: SystemTaskAccess.Registration? = null
        private var nextRegistrationAttemptAt = 0L
        private val refreshQueued = AtomicBoolean()
        private var receiverRegistered = false
        private val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) = scheduleRefresh()
        }
        private val refresh = Runnable {
            refreshQueued.set(false)
            if (active) current(app)
        }
        private val poll = object : Runnable {
            override fun run() {
                if (!active) return
                // 授权可能在首次启动或设置页返回后完成，周期性尝试升级为系统任务监听。
                if (registration == null && SystemClock.elapsedRealtime() >= nextRegistrationAttemptAt &&
                    granted(app, SystemTaskAccess.MANAGE_TASKS)) registerListener()
                current(app)
                handler.postDelayed(this,
                    if (registration == null) POLL_INTERVAL_MS else LISTENER_HEALTH_INTERVAL_MS)
            }
        }

        fun begin() {
            if (!active) return
            if (granted(app, SystemTaskAccess.MANAGE_TASKS)) registerListener()
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
                if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                else app.registerReceiver(receiver, filter)
                receiverRegistered = true
            }.onFailure { Timber.w("ForegroundApp screen_receiver_failed=%s", errorName(it)) }
            handler.post(poll)
        }

        private var lastRegistrationFailure: String? = null
        private fun registerListener() {
            nextRegistrationAttemptAt = SystemClock.elapsedRealtime() + LISTENER_HEALTH_INTERVAL_MS
            runCatching { SystemTaskAccess.register(::scheduleRefresh) }
                .onSuccess {
                    registration = it
                    lastRegistrationFailure = null
                    Timber.i("ForegroundApp monitor=task_listener")
                }.onFailure {
                    val reason = errorName(it)
                    if (reason != lastRegistrationFailure) {
                        Timber.w("ForegroundApp monitor=poll listener_unavailable=%s", reason)
                        lastRegistrationFailure = reason
                    }
                }
        }

        private fun scheduleRefresh() {
            if (active && refreshQueued.compareAndSet(false, true)) handler.postDelayed(refresh, 50L)
        }

        fun release() {
            runCatching { registration?.close() }
                .onFailure { Timber.w("ForegroundApp listener_unregister_failed=%s", errorName(it)) }
            registration = null
            if (receiverRegistered) runCatching { app.unregisterReceiver(receiver) }
            receiverRegistered = false
        }
    }
}
