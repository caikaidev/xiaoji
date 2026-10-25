package com.fuji.foundation.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import timber.log.Timber

/**
 * 前台常驻 Service 基类（迁移自 DuShan BridgeService 的通用部分）。
 *
 * 子类只需实现业务逻辑：
 *  - [onKeepAliveStart]：每次被启动（手动 / 开机 / 保活拉起）时回调，需幂等
 *  - [onKeepAliveStop]：用户显式停止时回调
 *  - 可选覆写 [buildNotification] / [notificationId] / [foregroundServiceType] / [holdWakeLock] / [holdWifiLock]
 *
 * 启停统一走 [KeepAlive.start] / [KeepAlive.stop]，以便保活调度记录状态。
 * 子类需要在宿主 AndroidManifest 中声明，并指定 `android:foregroundServiceType`。
 */
abstract class KeepAliveService : Service() {

    /** 前台通知 ID。 */
    protected open val notificationId: Int = DEFAULT_NOTIFICATION_ID

    /**
     * startForeground 使用的类型。默认 [ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST]，
     * 即使用 manifest 中声明的全部类型；如需按运行时权限动态叠加（如 location），覆写此方法。
     */
    protected open fun foregroundServiceType(): Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST

    /** [foregroundServiceType] 被系统拒绝（SecurityException）时改用的类型。 */
    protected open fun fallbackForegroundServiceType(): Int = foregroundServiceType()

    /** 是否持有 PartialWakeLock，防止息屏后 Doze 冻结后台线程。 */
    protected open val holdWakeLock: Boolean = true

    /** 是否在 WiFi 网络下持有 WifiLock，防止 WiFi 进入低功耗。 */
    protected open val holdWifiLock: Boolean = false

    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var wifiLock: WifiManager.WifiLock? = null

    /** 前台通知，默认展示应用名 + 常驻提示，点击打开启动页。 */
    protected open fun buildNotification(): Notification =
        KeepAliveNotification.build(this)

    /** 宿主的业务前置条件，覆盖开机、巡检和 START_STICKY 恢复入口。 */
    protected open fun canStartBusiness(): Boolean = true

    /** 每次启动命令回调（含系统 START_STICKY 重建），实现需幂等。[source] 为启动来源。 */
    protected abstract fun onKeepAliveStart(source: String?)

    /** 用户显式停止时回调，在 stopSelf 之前执行。 */
    protected open fun onKeepAliveStop() {}

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        KeepAliveNotification.ensureChannel(this)
        KeepAlive.markRunning(javaClass, true)
        Timber.i("%s.onCreate", javaClass.simpleName)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == KeepAlive.ACTION_STOP) {
            Timber.i("%s stopping by user", javaClass.simpleName)
            try {
                onKeepAliveStop()
            } finally {
                releaseLocks()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (!canStartBusiness()) {
            Timber.w("%s blocked by startup requirements", javaClass.simpleName)
            onKeepAliveStop()
            KeepAlive.stop(this, javaClass)
            releaseLocks()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val source = intent?.getStringExtra(KeepAlive.EXTRA_SOURCE) ?: KeepAlive.SOURCE_SYSTEM_RESTART
        val notification = buildNotification()
        try {
            ServiceCompat.startForeground(this, notificationId, notification, foregroundServiceType())
        } catch (e: SecurityException) {
            // Android 14+ 从后台（开机、保活拉起）启动时不能带 microphone 等"使用中"类型，退回兜底类型
            Timber.w(e, "%s startForeground rejected, retry with fallback type", javaClass.simpleName)
            ServiceCompat.startForeground(this, notificationId, notification, fallbackForegroundServiceType())
        }
        acquireLocks()
        KeepAlive.ensureScheduledIfActive(this)
        Timber.i("%s started (source=%s)", javaClass.simpleName, source)
        onKeepAliveStart(source)
        return START_STICKY
    }

    override fun onDestroy() {
        Timber.i("%s.onDestroy", javaClass.simpleName)
        releaseLocks()
        KeepAlive.markRunning(javaClass, false)
        super.onDestroy()
    }

    /** 更新前台通知内容（如展示运行状态）。 */
    protected fun refreshNotification() {
        KeepAliveNotification.notify(this, notificationId, buildNotification())
    }

    private fun acquireLocks() {
        if (holdWakeLock && wakeLock == null) {
            try {
                val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${packageName}:KeepAlive").apply {
                    setReferenceCounted(false)
                    acquire()
                }
                Timber.d("PartialWakeLock acquired")
            } catch (t: Throwable) {
                Timber.w(t, "Failed to acquire PartialWakeLock")
            }
        }
        if (holdWifiLock && wifiLock == null && isOnWifi()) {
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                // HIGH_PERF 在 API 29 标记 deprecated，但替代的 LOW_LATENCY 只在前台生效
                @Suppress("DEPRECATION")
                wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "${packageName}:KeepAlive")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
                Timber.d("WifiLock acquired")
            } catch (t: Throwable) {
                Timber.w(t, "Failed to acquire WifiLock")
            }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            .onFailure { Timber.w(it, "WakeLock release failed") }
        wakeLock = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
            .onFailure { Timber.w(it, "WifiLock release failed") }
        wifiLock = null
    }

    private fun isOnWifi(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    companion object {
        const val DEFAULT_NOTIFICATION_ID = 1001
    }
}

