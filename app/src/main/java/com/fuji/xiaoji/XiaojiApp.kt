package com.fuji.xiaoji

import android.app.Application
import android.os.Build
import com.fuji.foundation.Foundation
import com.fuji.foundation.FoundationConfig
import com.fuji.foundation.update.UpdateConfig
import com.fuji.xiaoji.websocket.ServerVoiceHandler
import com.fuji.xiaoji.voice.HomeVoiceRuntime
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.voice.VoiceRecognitionEvents
import timber.log.Timber

class XiaojiApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Foundation.init(
            this,
            FoundationConfig(
                debug = BuildConfig.DEBUG,
                logFilePrefix = "xiaoji",
                update = UpdateConfig(
                    // 构建时注入，见 app/build.gradle.kts 中的 xiaoji.updateUrl.*
                    defaultUrl = BuildConfig.UPDATE_URL,
                    // 如需运行时切换地址（渠道 / 环境 / 租户），可提供 urlProvider，
                    // 或在任意时机调用 UpdateManager.configure(...) / UpdateManager.setUpdateUrl(...)
                    // 白名单匹配用的设备标识默认 ANDROID_ID；如有业务设备号可通过 deviceIdProvider 替换
                ),
            )
        )
        // 所有语音统一交给服务器决策，H5 只观察状态。
        HomeVoiceRuntime.init(this)
        ServerVoiceHandler.init(this)
        VoiceController.queryHandler = VoiceRecognitionEvents.forwardingTo(ServerVoiceHandler)
        Timber.i("Xiaoji started: v%s(%d) %s %s",
            BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, Build.MANUFACTURER, Build.MODEL)
    }
}


