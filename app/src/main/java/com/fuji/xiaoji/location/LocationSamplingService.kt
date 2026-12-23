package com.fuji.xiaoji.location

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteException
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.fuji.xiaoji.MainActivity
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.device.AppDeviceIdentity
import timber.log.Timber

class LocationSamplingService : Service() {
    private val manager by lazy { getSystemService(Context.LOCATION_SERVICE) as LocationManager }
    private val worker = HandlerThread("location-sampling")
    private lateinit var handler: Handler
    private lateinit var store: PendingLocationStore
    private val uploadWorker = HandlerThread("location-upload")
    private lateinit var uploadHandler: Handler
    private lateinit var uploadStore: PendingLocationStore
    private lateinit var uploader: PendingLocationUploader
    @Volatile private var uploading = false
    private var listening = false
    // 以下定位状态仅在 worker 上访问。每个周期优先选择新到的 GPS 点。
    private val fixes = mutableMapOf<String, Location>()
    private var lastSavedNanos = 0L
    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val provider = location.provider ?: return
            if (location.elapsedRealtimeNanos > (fixes[provider]?.elapsedRealtimeNanos ?: 0L)) {
                fixes[provider] = location
            }
        }
        override fun onProviderDisabled(provider: String) { fixes.remove(provider) }
        override fun onProviderEnabled(provider: String) = Unit
        @Deprecated("旧版系统回调")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }
    private val sample = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtimeNanos()
            val fresh = fixes.values.filter {
                it.elapsedRealtimeNanos > lastSavedNanos && now - it.elapsedRealtimeNanos in 0..MAX_AGE_NANOS
            }
            val fix = fresh.firstOrNull { it.provider == LocationManager.GPS_PROVIDER }
                ?: fresh.maxByOrNull { it.elapsedRealtimeNanos }
            if (fix != null) {
                try {
                    store.append(fix)
                    lastSavedNanos = fix.elapsedRealtimeNanos
                } catch (e: SQLiteException) {
                    Timber.w(e, "本地定位写入失败")
                }
            }
            handler.postDelayed(this, INTERVAL_MS)
        }
    }
    private val upload = object : Runnable {
        override fun run() {
            if (!uploading) return
            try {
                uploader.flush { uploading }
            } catch (e: Exception) {
                Timber.w("定位补传失败，保留待上传记录：%s", e.javaClass.simpleName)
            }
            if (uploading) uploadHandler.postDelayed(this, INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        worker.start()
        handler = Handler(worker.looper)
        store = PendingLocationStore(this)
        uploadWorker.start()
        uploadHandler = Handler(uploadWorker.looper)
        // 两个工作线程各自管理数据库连接及关闭时机，避免停止时与采样或上传争用。
        uploadStore = PendingLocationStore(this)
        val client = ServerBdsClient()
        val equipCode = AppDeviceIdentity.equipCode(this)
        uploader = PendingLocationUploader(
            readPending = { uploadStore.readPending(it) },
            acknowledge = { uploadStore.acknowledge(listOf(it)) },
            upload = { client.submit(com.fuji.xiaoji.websocket.ServerEndpointSettings.httpUrl(this@LocationSamplingService), equipCode, BuildConfig.VERSION_NAME, it) },
        )
    }

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!BuildConfig.LOCATION_UPLOAD_ENABLED || !hasLocationPermission(this) ||
            !LocationManagerCompat.isLocationEnabled(manager)
        ) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (listening) return START_STICKY
        try {
            val notifications = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notifications.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "行车定位", NotificationManager.IMPORTANCE_LOW,
            ))
            val openHome = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            startForeground(NOTIFICATION_ID, NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("小集行车定位已开启")
                .setContentText("采集并上传经纬度和速度，断网后自动补传")
                .setContentIntent(openHome).setOngoing(true).build())
            val providers = manager.allProviders.filter {
                it == LocationManager.NETWORK_PROVIDER || (it == LocationManager.GPS_PROVIDER &&
                    checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
            }
            if (providers.isEmpty()) {
                stopSelf()
                return START_NOT_STICKY
            }
            for (provider in providers) manager.requestLocationUpdates(provider, INTERVAL_MS, 0f, listener, worker.looper)
            listening = true
            handler.postDelayed(sample, INTERVAL_MS)
            uploading = true
            uploadHandler.post(upload)
        } catch (e: RuntimeException) {
            Timber.w(e, "定位启动失败")
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        uploading = false
        uploadHandler.removeCallbacksAndMessages(null)
        uploadHandler.post { uploadStore.close() }
        uploadWorker.quitSafely()
        runCatching { manager.removeUpdates(listener) }
        handler.removeCallbacksAndMessages(null)
        handler.post { store.close() }
        worker.quitSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val INTERVAL_MS = 5_000L
        private const val MAX_AGE_NANOS = INTERVAL_MS * 2 * 1_000_000
        private const val CHANNEL_ID = "xiaoji_location"
        private const val NOTIFICATION_ID = 8432

        private fun hasLocationPermission(context: Context) =
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

        /** 从可见页面启动，以满足使用期间定位权限的要求。 */
        fun startIfAllowed(context: Context) {
            if (!BuildConfig.LOCATION_UPLOAD_ENABLED) return
            if (!hasLocationPermission(context)) return
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            if (!LocationManagerCompat.isLocationEnabled(manager)) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, LocationSamplingService::class.java))
            } catch (e: IllegalStateException) {
                Timber.w(e, "页面已离开前台，暂缓启动定位")
            } catch (e: SecurityException) {
                Timber.w(e, "定位权限已变化")
            }
        }

        fun stop(context: Context) {
            if (!BuildConfig.LOCATION_UPLOAD_ENABLED) return
            context.stopService(Intent(context, LocationSamplingService::class.java))
        }
    }
}
