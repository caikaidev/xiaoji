package com.fuji.xiaoji.web

import android.content.Context
import android.graphics.Bitmap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream

/** 本地模式拒绝外部导航、子资源以及 AssetLoader 未命中的请求，不交给网络兜底。 */
class HomeWebViewClient(context: Context, private val page: HomePagePolicy, private val pageStarted: () -> Unit = {},
    private val rendererGone: () -> Unit = {}) : WebViewClient() {
    private val assets = WebViewAssetLoader.Builder()
        .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context.applicationContext))
        .build()

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        !request.isForMainFrame || !page.allowsNavigation(request.url.toString())

    @Deprecated("旧版 WebView 回调的防御性兼容")
    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = !page.allowsNavigation(url)

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        if (request.method != "GET" && page.bridgeEnabled) return blocked()
        if (!page.allowsResource(url)) return blocked()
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
        }
    }

    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
        rendererGone()
        return true
    }

    private fun blocked() = WebResourceResponse(
        "text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)),
    )
}
