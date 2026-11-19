package com.fuji.xiaoji.web

import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream
import timber.log.Timber

/** 本地模式拒绝外部导航、子资源以及 AssetLoader 未命中的请求，不交给网络兜底。 */
class HomeWebViewClient(private val context: Context, private val page: HomePagePolicy, private val pageStarted: () -> Unit = {},
    private val rendererGone: () -> Unit = {},
    private val pageError: (String) -> Unit = {},
    private val navigationNotice: (String) -> Unit = {}) : WebViewClient() {
    private val assets = WebViewAssetLoader.Builder()
        .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context.applicationContext))
        .build()

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        if (NativePageNavigator.handle(context, request.url.toString(), request.isForMainFrame)) return true
        if (!request.isForMainFrame) {
            return page.bridgeEnabled || !page.allowsResource(request.url.toString())
        }
        return blockNavigation(request.url.toString(), request.hasGesture())
    }

    @Deprecated("旧版 WebView 回调的防御性兼容")
    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = blockNavigation(url)

    private fun blockNavigation(url: String, userInitiated: Boolean = false): Boolean {
        if (page.allowsNavigation(url)) return false
        val scheme = android.net.Uri.parse(url).scheme
        if (scheme.equals("tel", ignoreCase = true)) {
            Timber.tag("DialDiag").i("source=home event=tel_blocked gesture=%s", userInitiated)
        }
        // 忽略网页自动拉起 App 的尝试；用户点击时仅轻提示，不覆盖正常网页。
        Timber.i("忽略非网页导航: scheme=%s", scheme)
        if (userInitiated) navigationNotice("暂不支持此类链接，已保留当前网页")
        return true
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        if (request.method != "GET" && page.bridgeEnabled) return blocked()
        val allowed = if (request.isForMainFrame) page.allowsNavigation(url) else page.allowsResource(url)
        if (!allowed) {
            // 仅记录协议、域名和错误码，不输出 URL 查询参数中的凭据。
            Timber.w("首页资源被拦截: main=%s scheme=%s host=%s",
                request.isForMainFrame, request.url.scheme, request.url.host)
            return blocked()
        }
        if (!page.bridgeEnabled) return null
        return assets.shouldInterceptRequest(request.url)?.apply {
            responseHeaders = (responseHeaders ?: emptyMap()) + mapOf(
                // JavascriptInterface 对所有 frame 可见，因此本地页禁止嵌入 frame 和外部脚本。
                "Content-Security-Policy" to "default-src 'none'; script-src 'self'; style-src 'self'; " +
                    "frame-src 'none'; child-src 'none'; worker-src 'none'; object-src 'none'; " +
                    "connect-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
                "X-Content-Type-Options" to "nosniff",
            )
        } ?: blocked()
    }

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
        pageStarted()
        // 防御程序直接 loadUrl 或异常导航；不能只依赖导航回调判断来源。
        if (url == null || !page.allowsNavigation(url)) {
            view.removeJavascriptInterface(HomeBridge.NAME)
            view.stopLoading()
            Timber.w("停止非网页导航，不替换当前内容")
        }
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        Timber.w("首页资源加载失败: main=%s host=%s code=%d",
            request.isForMainFrame, request.url.host, error.errorCode)
        if (request.isForMainFrame && page.allowsNavigation(request.url.toString())) {
            pageError("首页加载失败（错误码 ${error.errorCode}），请检查网络和地址后重试。")
        }
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
        Timber.w("首页 HTTP 失败: main=%s host=%s status=%d",
            request.isForMainFrame, request.url.host, response.statusCode)
        if (request.isForMainFrame && page.allowsNavigation(request.url.toString())) {
            pageError("首页服务器返回 HTTP ${response.statusCode}，请稍后重试。")
        }
    }

    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        handler.cancel()
        // 子资源证书异常不覆盖整个页面；始终拒绝无效证书。
        if (error.url == view.url) pageError("首页 HTTPS 证书校验失败，请检查设备时间或联系网站维护方。")
    }

    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
        rendererGone()
        return true
    }

    private fun blocked() = WebResourceResponse(
        "text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)),
    )
}
