package com.fuji.xiaoji.phone

import android.Manifest
import android.content.Context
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
) {
    private val manager: TelephonyManager? = context.getSystemService(TelephonyManager::class.java)
    private var modernCallback: TelephonyCallback? = null
    private var legacyListener: PhoneStateListener? = null

    fun start() {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) {
            Timber.i("Cellular call monitor disabled: no telephony feature")
            return
        }
        val permissionsGranted = listOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.ANSWER_PHONE_CALLS)
            .all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
        if (!permissionsGranted) {
            Timber.i("Cellular call monitor disabled: phone permissions not granted")
            return
        }
        val telephony = manager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) = onStateChanged(state)
                }
                telephony.registerTelephonyCallback(context.mainExecutor, callback)
                modernCallback = callback
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        onStateChanged(state)
                    }
                }
                @Suppress("DEPRECATION")
                telephony.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                legacyListener = listener
            }
            Timber.i("Cellular call monitor registered (SDK=%s)", Build.VERSION.SDK_INT)
        }.onFailure { Timber.e(it, "Cellular call monitor registration failed") }
    }

    @Suppress("DEPRECATION")
    fun stop() {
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
    }
}
