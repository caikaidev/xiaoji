package com.fuji.xiaoji.service

import android.Manifest
import android.app.Notification
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat
import com.fuji.foundation.service.KeepAliveNotification
import com.fuji.foundation.service.KeepAliveService
import com.fuji.xiaoji.R
import com.fuji.xiaoji.voice.VoiceController
import timber.log.Timber

/**
 * 小集常驻前台服务，承载语音唤醒与命令词识别（[VoiceController]）。
 *
 * 前台服务类型：specialUse（常驻）+ microphone（后台录音）。Android 14+ 从后台（开机、保活拉起）
 * 启动时系统不允许带 microphone，此时退回仅 specialUse，语音等用户打开一次 App 后再开启。
 */
class XiaojiService : KeepAliveService() {

    override fun buildNotification(): Notification =
        KeepAliveNotification.build(
            this,
            title = getString(R.string.app_name),
            text = getString(R.string.service_notification_body),
            smallIcon = R.drawable.ic_notification,
        )

    override fun foregroundServiceType(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        }
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        if (hasRecordAudio()) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        return type
    }

    override fun fallbackForegroundServiceType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        }

    override fun onKeepAliveStart(source: String?) {
        val micAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            (getForegroundServiceType() and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0
        Timber.d("XiaojiService running (source=%s, micAllowed=%s)", source, micAllowed)
        VoiceController.start(this, micAllowed)
    }

    override fun onKeepAliveStop() {
        VoiceController.stop()
    }

    override fun onDestroy() {
        VoiceController.stop()
        super.onDestroy()
    }

    private fun hasRecordAudio() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}
