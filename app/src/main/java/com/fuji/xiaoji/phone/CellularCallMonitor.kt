package com.fuji.xiaoji.phone

import android.Manifest
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import timber.log.Timber

/**
 * 只监听手机本机蜂窝电话状态，不尝试从蓝牙 HFP/VoIP 推断来电。
 * Android 12+ 使用 TelephonyCallback；Android 8–11 保留 PhoneStateListener。
 */
class CellularCallMonitor(
    private val context: Context,
    private val onStateChanged: (Int) -> Unit,
    private val onIncomingNumber: (String) -> Unit = {},
) {
    private val manager: TelephonyManager? = context.getSystemService(TelephonyManager::class.java)
    private var modernCallback: TelephonyCallback? = null
    private var legacyListener: PhoneStateListener? = null
    private var numberReceiver: BroadcastReceiver? = null
    private var lastNumber: String? = null
    private var lastNumberAt: Long = 0L

    /** 本通来电广播可能先于 TelephonyCallback；只使用最近 3 秒缓存。 */
    fun recentIncomingNumber(): String? =
        lastNumber?.takeIf { SystemClock.elapsedRealtime() - lastNumberAt < 3_000L }

    fun start() {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) {
            CellularCallDiagnostics.monitor = "未注册：设备未声明 telephony 功能"
            Timber.i("Cellular call monitor disabled: no telephony feature")
            return
        }
        // 为了隔离故障，只要 READ_PHONE_STATE 就允许诊断来电事件。
        // ANSWER_PHONE_CALLS 仅在真正点击“接听”时校验。
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED) {
            CellularCallDiagnostics.monitor = "未注册：电话状态权限未授权"
            Timber.i("Cellular call monitor disabled: READ_PHONE_STATE missing")
            return
        }
        val telephony = manager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        clearPreviousNumber(state)
                        onStateChanged(state)
                    }
                }
                telephony.registerTelephonyCallback(context.mainExecutor, callback)
                modernCallback = callback
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        clearPreviousNumber(state)
                        onStateChanged(state)
                    }
                }
                @Suppress("DEPRECATION")
                telephony.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                legacyListener = listener
            }
            CellularCallDiagnostics.monitor = "已注册（SDK ${Build.VERSION.SDK_INT}）"
            Timber.i("Cellular call monitor registered (SDK=%s)", Build.VERSION.SDK_INT)
            registerIncomingNumberReceiver()
        }.onFailure {
            CellularCallDiagnostics.monitor = "注册失败：${it.javaClass.simpleName}"
            Timber.e(it, "Cellular call monitor registration failed")
        }
    }

    /** 防止刚挂断后一通电话的号码被下一通短间隔来电误用。 */
    private fun clearPreviousNumber(state: Int) {
        if (state != TelephonyManager.CALL_STATE_RINGING) {
            lastNumber = null
            lastNumberAt = 0L
        }
    }

    @Suppress("DEPRECATION")
    private fun registerIncomingNumberReceiver() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG)
            != PackageManager.PERMISSION_GRANTED) {
            Timber.i("Cellular caller number unavailable: READ_CALL_LOG missing")
            return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED ||
                    intent.getStringExtra(TelephonyManager.EXTRA_STATE) != TelephonyManager.EXTRA_STATE_RINGING ||
                    !intent.hasExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)) return
                val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)?.trim().orEmpty()
                if (number.isBlank()) return
                lastNumber = number
                lastNumberAt = SystemClock.elapsedRealtime()
                // 不写电话号码到日志；系统可能发两次广播。
                Timber.i("Cellular incoming number received, length=%d", number.length)
                onIncomingNumber(number)
            }
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver,
                IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED)
            numberReceiver = receiver
            Timber.i("Cellular incoming-number receiver registered")
        }.onFailure { Timber.w(it, "Cellular incoming-number receiver registration failed") }
    }

    @Suppress("DEPRECATION")
    fun stop() {
        numberReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        numberReceiver = null
        lastNumber = null
        lastNumberAt = 0L
        manager?.let { telephony ->
            modernCallback?.let { callback ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { telephony.unregisterTelephonyCallback(callback) }
                        .onFailure { Timber.w(it, "Unregister call callback failed") }
                }
            }
            legacyListener?.let { listener ->
                runCatching { telephony.listen(listener, PhoneStateListener.LISTEN_NONE) }
                    .onFailure { Timber.w(it, "Unregister phone listener failed") }
            }
        }
        modernCallback = null
        legacyListener = null
        CellularCallDiagnostics.monitor = "已停止"
    }
}
