package com.fuji.xiaoji

import android.app.Application
import android.os.Build
import com.fuji.foundation.Foundation
import com.fuji.foundation.FoundationConfig
import com.fuji.foundation.update.UpdateConfig
import com.fuji.xiaoji.assistant.Assistant
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.fuji.xiaoji.websocket.ServerVoiceHandler
import com.fuji.xiaoji.voice.RoutingVoiceQueryHandler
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
        // 本地 H5 决策并明确委托执行；无 Bridge 的远程模式保留原生流程。
        Assistant.init(this)
        HomeVoiceRuntime.init(this)
        ServerVoiceHandler.init(this)
        val fallback = if (HomeVoiceRuntime.enabled) HomeVoiceRuntime
            else VoiceRecognitionEvents.forwardingTo(Assistant)
        VoiceController.queryHandler = RoutingVoiceQueryHandler(
            { ServerWebSocket.configuration(this).url.isNotBlank() }, ServerVoiceHandler, fallback,
        )
        Timber.i("Xiaoji started: v%s(%d) %s %s",
            BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, Build.MANUFACTURER, Build.MODEL)
    }
}


