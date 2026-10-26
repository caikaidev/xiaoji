package com.fuji.xiaoji.web

import android.content.Context
import com.fuji.xiaoji.BuildConfig

/** 首页地址独立持久化，空值始终表示使用 APK 内的 Mock。 */
object HomePageSettings {
    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences("home_page", Context.MODE_PRIVATE)

    fun url(context: Context): String = preferences(context).getString("url", "").orEmpty()

    fun page(context: Context): HomePagePolicy =
        HomePagePolicy.fromConfiguredUrl(url(context), BuildConfig.HOME_ALLOWED_HOSTS)

    fun save(context: Context, url: String) {
        require(HomePagePolicy.configurationError(url) == null)
        preferences(context).edit().putString("url", url.trim()).apply()
    }
}
