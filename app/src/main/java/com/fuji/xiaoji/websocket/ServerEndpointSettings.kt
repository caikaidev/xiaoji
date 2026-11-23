package com.fuji.xiaoji.websocket

import android.content.Context
import com.fuji.xiaoji.BuildConfig
import java.net.URI

object ServerEndpointSettings {
    private const val PREF = "server_endpoint_settings"
    private const val HTTP_URL = "http_url"

    fun httpUrl(context: Context): String {
        if (BuildConfig.PRODUCTION) return BuildConfig.HTTP_URL
        val savedUrl = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(HTTP_URL, null)?.trimEnd('/')
        // 旧版设置页可能已将旧默认地址保存到设备。
        return savedUrl?.takeUnless { it == "http://120.26.47.4:9611" } ?: BuildConfig.HTTP_URL.trimEnd('/')
    }

    fun validateHttp(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return "HTTP 地址格式不正确"
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank() ||
            uri.userInfo != null || uri.fragment != null || uri.query != null ||
            uri.port > 65535 || uri.port < -1) return "请输入完整的 http:// 或 https:// 地址（不能包含查询参数）"
        return null
    }

    fun saveHttpUrl(context: Context, url: String) {
        require(validateHttp(url) == null)
        check(context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(HTTP_URL, url.trimEnd('/')).commit()) { "配置保存失败" }
    }
}
