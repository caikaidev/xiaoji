package com.fuji.xiaoji.web

import java.net.URI
import java.util.Locale

/** 与 Android 解耦的首页来源策略。远程页面使用独立模式，绝不继承本地 Bridge。 */
class HomePagePolicy(remoteUrl: String = "", allowedHosts: String = "") {
    private val remoteHosts = allowedHosts.split(',').map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() && it != LOCAL_HOST }.toSet()
    // www 与裸域、站点自身子域名可互跳；必须按域名边界匹配，不能只比较字符串前缀。
    private val navigationHosts = remoteHosts.map { host ->
        host.removePrefix("www.").takeIf { '.' in it } ?: host
    }.toSet()
    val entryUrl: String = remoteUrl.trim().takeIf { isAllowedRemote(it) } ?: LOCAL_URL
    val bridgeEnabled: Boolean = entryUrl == LOCAL_URL

    fun allowsNavigation(url: String): Boolean =
        if (bridgeEnabled) isLocalPage(url) else parse(url)?.let { uri ->
            val host = uri.host?.lowercase(Locale.ROOT)
            isRemoteHttps(uri) && navigationHosts.any { host == it || host?.endsWith(".$it") == true }
        } == true

    fun allowsResource(url: String): Boolean = if (bridgeEnabled) {
        parse(url)?.let { isLocalOrigin(it) && it.rawQuery == null && it.rawPath in LOCAL_PATHS } == true
    } else {
        // 远程页面没有原生 Bridge，允许正常的 HTTPS CDN、图片及接口请求。
        parse(url)?.let(::isRemoteHttps) == true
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

        /** 用户保存的地址授权该站点及其子域名导航；HTTPS 子资源可跨域，远程页不会获得 Bridge。 */
        fun fromConfiguredUrl(url: String, additionalAllowedHosts: String = ""): HomePagePolicy {
            val cleaned = url.trim()
            val host = configuredHost(cleaned) ?: return HomePagePolicy()
            return HomePagePolicy(cleaned, "$host,$additionalAllowedHosts")
        }

        fun configurationError(url: String): String? {
            if (url.isBlank()) return null
            return if (configuredHost(url.trim()) != null) null else
                "请输入有效的 HTTPS 地址（默认端口或 443），不能包含账号密码或使用本地资源域名"
        }

        private fun configuredHost(url: String): String? = parse(url)?.takeIf {
            isHttps(it) && !it.host.equals(LOCAL_HOST, ignoreCase = true)
        }?.host

        fun isLocalPage(url: String?): Boolean = parse(url)?.let {
            isLocalOrigin(it) && it.rawPath == "/assets/home/index.html" && it.rawQuery == null
        } == true

        private fun isRemoteHttps(uri: URI) = isHttps(uri) &&
            !uri.host.equals(LOCAL_HOST, ignoreCase = true)

        private fun isLocalOrigin(uri: URI) = isHttps(uri) && uri.host.equals(LOCAL_HOST, ignoreCase = true)
        private fun isHttps(uri: URI) = uri.scheme.equals("https", ignoreCase = true) &&
            !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.port in setOf(-1, 443)
        private fun parse(url: String?): URI? = url?.let { runCatching { URI(it) }.getOrNull() }
    }
}
