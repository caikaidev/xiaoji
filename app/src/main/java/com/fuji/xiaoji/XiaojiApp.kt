package com.fuji.xiaoji

import android.app.Application
import android.os.Build
import com.fuji.foundation.Foundation
import com.fuji.foundation.FoundationConfig
import com.fuji.foundation.update.UpdateConfig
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
                    defaultUrl = BuildConfig.UPDATE_URL,
                    // 白名单匹配用的设备标识，默认 ANDROID_ID；如有业务设备号可在此替换
                ),
            )
        )
        Timber.i("Xiaoji started: v%s(%d) %s %s",
            BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, Build.MANUFACTURER, Build.MODEL)
    }
}
