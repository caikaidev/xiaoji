package com.fuji.xiaoji.web

import android.content.Context
import com.fuji.xiaoji.BuildConfig

/** 未保存首页地址时使用构建默认值，主动保存空值时使用 APK 内的 Mock。 */
object HomePageSettings {
    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(
            if (BuildConfig.PRODUCTION) "prod_home_page" else "home_page",
            Context.MODE_PRIVATE,
        )

    fun url(context: Context): String =
        preferences(context).getString("url", BuildConfig.HOME_URL).orEmpty()

    fun page(context: Context): HomePagePolicy =
        HomePagePolicy.fromConfiguredUrl(url(context), BuildConfig.HOME_ALLOWED_HOSTS)

    fun save(context: Context, url: String) {
        require(HomePagePolicy.configurationError(url) == null)
        preferences(context).edit().putString("url", url.trim()).apply()
    }
}
