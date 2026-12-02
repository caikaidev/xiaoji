package com.fuji.xiaoji

import android.app.Application
import android.os.Build
import com.fuji.foundation.Foundation
import com.fuji.foundation.FoundationConfig
import com.fuji.foundation.update.ApkDownloadManager
import com.fuji.foundation.update.UpdateConfig
import com.fuji.foundation.update.DeviceIds
import com.fuji.xiaoji.camera.CameraTestEvidence
import com.fuji.xiaoji.update.ServerVersionClient
import com.fuji.xiaoji.update.UpdateAnnouncer
import com.fuji.xiaoji.websocket.ExternalAppLauncher
import com.fuji.xiaoji.websocket.ServerVoiceHandler
import com.fuji.xiaoji.websocket.NetworkOutageDialog
import com.fuji.xiaoji.voice.HomeVoiceRuntime
import com.fuji.xiaoji.voice.StreamingTtsPlayback
import com.fuji.xiaoji.voice.VoiceConfig
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.voice.VoiceRecognitionEvents
import com.fuji.xiaoji.voice.XfTtsClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import timber.log.Timber

class XiaojiApp : Application() {
    private val updateAnnouncer by lazy {
        val config = VoiceConfig.fromBuild()
        val tts = XfTtsClient(OkHttpClient(), config)
        UpdateAnnouncer(CoroutineScope(SupervisorJob() + Dispatchers.Default)) { text ->
            check(config.isConfigured) { "尚未配置讯飞密钥" }
            VoiceController.withServerPlayback {
                StreamingTtsPlayback.play(this, tts, text) {
                    Timber.tag("UpdateTts").i("开始升级语音提示")
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(ExternalAppLauncher)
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
                    onUpdateAvailable = { updateAnnouncer.announce() },
                ),
            )
        )
        CameraTestEvidence.cleanupOnStartup(this)
        ApkDownloadManager.cleanupPreviousInstallation(this)
        com.fuji.foundation.update.RequiredUpdate.restore(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            com.fuji.xiaoji.camera.HikCameraSource.isHdsInstalled(this)) {
            com.fuji.xiaoji.camera.HikCameraSource.initialize(this)
        }
        // 所有语音统一交给服务器决策，H5 只观察状态。
        HomeVoiceRuntime.init(this)
        ServerVoiceHandler.init(this)
        VoiceController.queryHandler = VoiceRecognitionEvents.forwardingTo(ServerVoiceHandler)
        NetworkOutageDialog(this)
        Timber.i("Xiaoji started: v%s(%d) %s %s",
            BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, Build.MANUFACTURER, Build.MODEL)
    }
}
