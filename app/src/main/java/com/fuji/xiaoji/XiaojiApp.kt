package com.fuji.xiaoji

import android.app.Application
import android.os.Build
import com.fuji.foundation.Foundation
import com.fuji.foundation.FoundationConfig
import com.fuji.foundation.update.ApkDownloadManager
import com.fuji.foundation.update.UpdateConfig
import com.fuji.xiaoji.audio.StartupVolumePolicy
import com.fuji.xiaoji.camera.CameraTestEvidence
import com.fuji.xiaoji.device.AppDeviceIdentity
import com.fuji.xiaoji.permission.StartupPermissions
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
        AppDeviceIdentity.init(this)
        val versionClient = ServerVersionClient()
        val automaticCarUpdate = BuildConfig.FLAVOR == "xiaoji" && (BuildConfig.PRODUCTION ||
            checkSelfPermission("android.permission.INSTALL_PACKAGES") ==
            android.content.pm.PackageManager.PERMISSION_GRANTED)
        Foundation.init(
            this,
            FoundationConfig(
                debug = BuildConfig.DEBUG,
                logFilePrefix = "xiaoji",
                update = UpdateConfig(
                    // 更新统一使用业务 HTTP 地址，忽略历史手动覆盖值。
                    defaultUrl = com.fuji.xiaoji.websocket.ServerEndpointSettings.httpUrl(this) + "/app-api/app/version",
                    allowUrlOverride = false,
                    deviceIdProvider = AppDeviceIdentity::equipCode,
                    infoProvider = { url ->
                        versionClient.check(
                            com.fuji.xiaoji.websocket.ServerEndpointSettings.httpUrl(this).trimEnd('/') + "/app-api/app/version",
                            AppDeviceIdentity.equipCode(this),
                            BuildConfig.VERSION_NAME,
                            BuildConfig.VERSION_CODE.toLong(),
                        )
                    },
                    onUpdateAvailable = { updateAnnouncer.announce() },
                    // 仅平台签名车机交付包（或已获平台安装权限的车机测试包）自动下载，确认后静默升级。
                    silentInstall = automaticCarUpdate,
                    automaticDownload = automaticCarUpdate,
                ),
            )
        )
        // 平台授权在门禁和业务 SDK 之前完成；普通手机不调用管理接口，继续手动授权。
        StartupPermissions.initializePlatformPermissions(this)
        // 车机端启动后将系统所有音量流调至最大；司机端通过 BuildConfig 开关跳过。
        StartupVolumePolicy.applyOnStartup(this)
        CameraTestEvidence.cleanupOnStartup(this)
        ApkDownloadManager.cleanupPreviousInstallation(this)
        if (automaticCarUpdate) {
            // 自动升级不在下载阶段拦截语音等业务，也不继承旧版的强更弹框状态。
            com.fuji.foundation.update.RequiredUpdate.remember(this,
                com.fuji.foundation.update.UpdateResult.NoUpdate("automatic car update"))
        } else {
            com.fuji.foundation.update.RequiredUpdate.restore(this)
        }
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
