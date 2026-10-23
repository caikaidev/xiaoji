package com.fuji.xiaoji.web

import java.net.URI
import java.util.Locale

/** 与 Android 解耦的首页来源策略。远程页面使用独立模式，绝不继承本地 Bridge。 */
class HomePagePolicy(remoteUrl: String = "", allowedHosts: String = "") {
    private val remoteHosts = allowedHosts.split(',').map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() && it != LOCAL_HOST }.toSet()
    val entryUrl: String = remoteUrl.trim().takeIf { isAllowedRemote(it) } ?: LOCAL_URL
    val bridgeEnabled: Boolean = entryUrl == LOCAL_URL

    fun allowsNavigation(url: String): Boolean =
        if (bridgeEnabled) isLocalPage(url) else isAllowedRemote(url)

    fun allowsResource(url: String): Boolean = if (bridgeEnabled) {
        parse(url)?.let { isLocalOrigin(it) && it.rawQuery == null && it.rawPath in LOCAL_PATHS } == true
    } else {
        isAllowedRemote(url)
    }

    private fun isAllowedRemote(url: String): Boolean = parse(url)?.let {
        isHttps(it) && it.host.lowercase(Locale.ROOT) in remoteHosts
    } == true

    companion object {
        const val LOCAL_HOST = "appassets.androidplatform.net"
        const val LOCAL_URL = "https://$LOCAL_HOST/assets/home/index.html"
        private val LOCAL_PATHS = setOf(
            "/assets/home/index.html", "/assets/home/mock.js", "/assets/home/mock.css",
            "/assets/home/xiaoji-bridge.js",
        )

        fun isLocalPage(url: String?): Boolean = parse(url)?.let {
            isLocalOrigin(it) && it.rawPath == "/assets/home/index.html" && it.rawQuery == null
        } == true

        private fun isLocalOrigin(uri: URI) = isHttps(uri) && uri.host.equals(LOCAL_HOST, ignoreCase = true)
        private fun isHttps(uri: URI) = uri.scheme.equals("https", ignoreCase = true) &&
            !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.port in setOf(-1, 443)
        private fun parse(url: String?): URI? = url?.let { runCatching { URI(it) }.getOrNull() }
    }
}
