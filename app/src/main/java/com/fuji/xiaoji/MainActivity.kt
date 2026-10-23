package com.fuji.xiaoji

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import com.fuji.xiaoji.web.HomeBridge
import com.fuji.xiaoji.web.HomePagePolicy
import com.fuji.xiaoji.web.HomeWebViewClient
import timber.log.Timber

/** 启动页仅承载 H5；原生控制入口由本地页面的最小 Bridge 打开。 */
class MainActivity : AppHostActivity() {
    private lateinit var webView: WebView
    private val page = HomePagePolicy(BuildConfig.HOME_URL, BuildConfig.HOME_ALLOWED_HOSTS)
    private var openingSettings = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        val root = findViewById<ViewGroup>(R.id.home_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        webView = findViewById(R.id.home_web_view)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true)
            // 本地模式完全禁止网络回退，所有内容必须由 AssetLoader 提供。
            blockNetworkLoads = page.bridgeEnabled
        }
        webView.webViewClient = HomeWebViewClient(this, page)
        if (page.bridgeEnabled) {
            webView.addJavascriptInterface(HomeBridge {
                runOnUiThread {
                    // JS 在 WebView 工作线程回调；切回主线程后再检查页面和生命周期。
                    if (!isFinishing && !isDestroyed && !openingSettings &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        HomePagePolicy.isLocalPage(webView.url)
                    ) {
                        openingSettings = true
                        startActivity(Intent(this, SettingsActivity::class.java))
                    }
                }
            }, HomeBridge.NAME)
        }
        if (BuildConfig.HOME_URL.isNotBlank() && page.bridgeEnabled) {
            Timber.w("首页远程 URL 未通过 HTTPS 域名白名单校验，使用本地 Mock")
        }
        val webState = savedInstanceState?.takeIf { it.getString(STATE_SOURCE) == page.entryUrl }
            ?.getBundle(STATE_WEB)
        if (webState == null || webView.restoreState(webState) == null) {
            webView.loadUrl(page.entryUrl)
        }
        // 保留原首页启动顺序，与 WebView 生命周期分离。
        startHomeServices(savedInstanceState)
    }

    override fun onResume() {
        super.onResume()
        openingSettings = false
        webView.onResume()
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_SOURCE, page.entryUrl)
        outState.putBundle(STATE_WEB, Bundle().also { webView.saveState(it) })
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        // 不调用全局 pauseTimers，也不停止语音服务。
        webView.stopLoading()
        webView.removeJavascriptInterface(HomeBridge.NAME)
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.webViewClient = android.webkit.WebViewClient()
        webView.webChromeClient = null
        webView.removeAllViews()
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val STATE_WEB = "home.web"
        private const val STATE_SOURCE = "home.source"
    }
}
