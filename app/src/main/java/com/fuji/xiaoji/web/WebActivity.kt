package com.fuji.xiaoji.web

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import com.fuji.xiaoji.permission.PermissionGuardActivity
import com.fuji.xiaoji.R
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import timber.log.Timber

/**
 * 内嵌网页：语音指令"打开 xx 网页"和调试页都用它。
 * http / https 在页内打开；tel:、intent:、其他 App 的 scheme 交给系统；返回键先后退网页，退到底再关闭。
 */
class WebActivity : PermissionGuardActivity() {

    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private lateinit var errorView: View
    private lateinit var errorText: TextView
    private lateinit var toolbar: MaterialToolbar
    /** 当前主页面是否加载失败；失败后的 onPageFinished 不能把失败页盖掉。 */
    private var mainFrameFailed = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (permissionGateBlocked) return
        setContentView(R.layout.activity_web)
        toolbar = findViewById(R.id.web_toolbar)
        webView = findViewById(R.id.web_view)
        progress = findViewById(R.id.web_progress)
        errorView = findViewById(R.id.web_error)
        errorText = findViewById(R.id.web_error_text)

        toolbar.title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        toolbar.setNavigationOnClickListener { finish() }
        findViewById<MaterialButton>(R.id.web_retry).setOnClickListener {
            mainFrameFailed = false
            errorView.visibility = View.GONE
            webView.reload()
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        webView.webViewClient = Client()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                if (!title.isNullOrBlank() && intent.getStringExtra(EXTRA_TITLE).isNullOrBlank()) toolbar.title = title
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            load(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (permissionGateBlocked || !::webView.isInitialized) return
        setIntent(intent)
        toolbar.title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        load(intent)
    }

    private fun load(intent: Intent) {
        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        Timber.i("Web open host=%s", Uri.parse(url).host)
        mainFrameFailed = false
        errorView.visibility = View.GONE
        webView.loadUrl(url)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::webView.isInitialized) webView.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (!permissionGateBlocked && ::webView.isInitialized) webView.onResume()
    }

    override fun onPause() {
        if (::webView.isInitialized) webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        // 先从界面上拿掉再销毁，避免泄漏
        if (::webView.isInitialized) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (NativePageNavigator.handle(this@WebActivity, request.url.toString(), request.isForMainFrame)) return true
            val uri = request.url
            if (uri.scheme == "http" || uri.scheme == "https") return false
            openExternal(uri)
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            mainFrameFailed = false
        }

        override fun onPageFinished(view: WebView, url: String?) {
            errorView.visibility = if (mainFrameFailed) View.VISIBLE else View.GONE
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            Timber.w("Web load failed host=%s code=%d", request.url.host, error.errorCode)
            mainFrameFailed = true
            errorText.text = getString(R.string.web_load_failed_detail, error.description)
            errorView.visibility = View.VISIBLE
        }
    }

    /** tel:、intent://、其他 App 的 scheme 交给系统，没有能处理的 App 就忽略。 */
    private fun openExternal(uri: Uri) {
        val intent = if (uri.scheme == "intent") {
            runCatching { Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME) }.getOrNull() ?: return
        } else {
            Intent(Intent.ACTION_VIEW, uri)
        }
        // 网页给的 intent:// 不允许指定组件，避免被用来打开 App 内部页面
        intent.addCategory(Intent.CATEGORY_BROWSABLE).component = null
        intent.selector = null
        runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onSuccess {
                if (uri.scheme.equals("tel", ignoreCase = true)) {
                    Timber.tag("DialDiag").i("source=web event=tel_intent_submitted")
                }
            }
            .onFailure {
                if (uri.scheme.equals("tel", ignoreCase = true)) {
                    Timber.tag("DialDiag").w("source=web event=tel_intent_failed error=%s", it.javaClass.simpleName)
                }
                Timber.w("No app for scheme=%s", uri.scheme)
            }
    }

    companion object {
        private const val EXTRA_URL = "url"
        private const val EXTRA_TITLE = "title"

        fun start(context: Context, url: String, title: String? = null) {
            context.startActivity(
                Intent(context, WebActivity::class.java)
                    .putExtra(EXTRA_URL, url)
                    .putExtra(EXTRA_TITLE, title)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }
}

