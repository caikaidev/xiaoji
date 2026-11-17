package com.fuji.xiaoji.web

import java.net.URI
import java.util.Locale

/** 与 Android 解耦的首页来源策略。远程页面使用独立模式，绝不继承本地 Bridge。 */
class HomePagePolicy(remoteUrl: String = "", allowedHosts: String = "") {
    private val remoteHosts = allowedHosts.split(',').map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() && it != LOCAL_HOST }.toSet()
    val entryUrl: String = remoteUrl.trim().takeIf { isAllowedRemote(it) } ?: LOCAL_URL
    val bridgeEnabled: Boolean = entryUrl == LOCAL_URL

    // 远程网页不携带原生 Bridge，按普通浏览器允许 HTTP/HTTPS 跨站导航。
    fun allowsNavigation(url: String): Boolean =
        if (bridgeEnabled) isLocalPage(url) else parse(url)?.let(::isRemoteWeb) == true

    fun allowsResource(url: String): Boolean = if (bridgeEnabled) {
        parse(url)?.let { isLocalOrigin(it) && it.rawQuery == null && it.rawPath in LOCAL_PATHS } == true
    } else {
        // 远程页面没有原生 Bridge，允许正常的 HTTP/HTTPS CDN、图片及接口请求。
        parse(url)?.let(::isRemoteWeb) == true
    }

    private fun isAllowedRemote(url: String): Boolean = parse(url)?.let {
        isWeb(it) && it.host.lowercase(Locale.ROOT) in remoteHosts
    } == true

    companion object {
        const val LOCAL_HOST = "appassets.androidplatform.net"
        const val LOCAL_URL = "https://$LOCAL_HOST/assets/home/index.html"
        private val LOCAL_PATHS = setOf(
            "/assets/home/index.html", "/assets/home/mock.js", "/assets/home/mock.css",
            "/assets/home/xiaoji-bridge.js",
        )

        /** 配置地址只决定入口；远程 HTTP/HTTPS 导航和资源可跨站，始终不获得本地 Bridge。 */
        fun fromConfiguredUrl(url: String, additionalAllowedHosts: String = ""): HomePagePolicy {
            val cleaned = url.trim()
            val host = configuredHost(cleaned) ?: return HomePagePolicy()
            return HomePagePolicy(cleaned, "$host,$additionalAllowedHosts")
        }

        fun configurationError(url: String): String? {
            if (url.isBlank()) return null
            return if (configuredHost(url.trim()) != null) null else
                "请输入完整的 HTTP 或 HTTPS 地址，可带端口；不能包含账号密码或使用本地资源域名"
        }

        private fun configuredHost(url: String): String? = parse(url)?.takeIf {
            isWeb(it) && !it.host.equals(LOCAL_HOST, ignoreCase = true)
        }?.host

        fun isLocalPage(url: String?): Boolean = parse(url)?.let {
            isLocalOrigin(it) && it.rawPath == "/assets/home/index.html" && it.rawQuery == null
        } == true

        private fun isRemoteWeb(uri: URI) = isWeb(uri) &&
            !uri.host.equals(LOCAL_HOST, ignoreCase = true)

        private fun isLocalOrigin(uri: URI) = isHttps(uri) && uri.host.equals(LOCAL_HOST, ignoreCase = true)
        private fun isWeb(uri: URI) =
            (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)) &&
                !uri.host.isNullOrBlank() && uri.rawUserInfo == null && (uri.port == -1 || uri.port in 1..65535)

        private fun isHttps(uri: URI) = uri.scheme.equals("https", ignoreCase = true) &&
            !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.port in setOf(-1, 443)
        private fun parse(url: String?): URI? = url?.let { runCatching { URI(it) }.getOrNull() }
    }
}

