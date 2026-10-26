package com.fuji.xiaoji.voice

import android.content.Context
import android.content.Intent
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.MainActivity
import com.fuji.xiaoji.web.HomePagePolicy
import timber.log.Timber

/** 首页只展示语音状态；WS 请求不依赖 WebView 是否就绪。 */
object HomeVoiceRuntime {
    val enabled = HomePagePolicy(BuildConfig.HOME_URL, BuildConfig.HOME_ALLOWED_HOSTS).bridgeEnabled
    private lateinit var app: Context
    var homeVisible: Boolean = false

    fun init(context: Context) { app = context.applicationContext }

    fun homeIntent(context: Context) = Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun wake() {
        runCatching { app.startActivity(homeIntent(app)) }
            .onSuccess { Timber.i("语音请求恢复 H5 首页") }
            .onFailure { Timber.w(it, "语音恢复首页失败，请点击语音通知") }
    }

    fun cancel() { VoiceController.cancelPanel() }
}
