package com.fuji.xiaoji

import android.app.Application
import android.os.Build
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.fuji.foundation.Foundation
import com.fuji.foundation.FoundationConfig
import com.fuji.foundation.update.UpdateConfig
import com.fuji.foundation.update.DeviceIds
import com.fuji.xiaoji.update.ServerVersionClient
import com.fuji.xiaoji.websocket.ServerVoiceHandler
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.fuji.xiaoji.voice.HomeVoiceRuntime
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.voice.VoiceRecognitionEvents
import timber.log.Timber

class XiaojiApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val versionClient = ServerVersionClient()
        Foundation.init(
            this,
            FoundationConfig(
                debug = BuildConfig.DEBUG,
                logFilePrefix = "xiaoji",
                update = UpdateConfig(
                    // 更新统一使用业务 HTTP 地址，忽略历史手动覆盖值。
                    defaultUrl = com.fuji.xiaoji.websocket.ServerEndpointSettings.httpUrl(this) + "/app-api/app/version",
                    allowUrlOverride = false,
                    infoProvider = { url ->
                        versionClient.check(com.fuji.xiaoji.websocket.ServerEndpointSettings.httpUrl(this).trimEnd('/') + "/app-api/app/version", DeviceIds.androidId(this), BuildConfig.VERSION_NAME,
                            BuildConfig.VERSION_CODE.toLong())
                    },
                ),
            )
        )
        com.fuji.foundation.update.RequiredUpdate.restore(this)
        // 所有语音统一交给服务器决策，H5 只观察状态。
        HomeVoiceRuntime.init(this)
        ServerVoiceHandler.init(this)
        VoiceController.queryHandler = VoiceRecognitionEvents.forwardingTo(ServerVoiceHandler)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                ServerWebSocket.recoverOnForeground(this@XiaojiApp)
            }
        })
        Timber.i("Xiaoji started: v%s(%d) %s %s",
            BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, Build.MANUFACTURER, Build.MODEL)
    }
}


