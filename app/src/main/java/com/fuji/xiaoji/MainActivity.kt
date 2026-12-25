package com.fuji.xiaoji

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.util.TypedValue
import android.webkit.WebView
import android.widget.Toast
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.voice.ui.VoicePanelBinder
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import kotlin.math.roundToInt
import com.fuji.foundation.update.UpdateManager
import com.fuji.foundation.update.AutomaticUpdateProgress
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.fuji.xiaoji.device.AppDeviceIdentity
import com.fuji.xiaoji.web.HomeBridge
import com.fuji.xiaoji.web.bridge.HomeBridgeHost
import com.fuji.xiaoji.web.HomePagePolicy
import com.fuji.xiaoji.web.HomePageSettings
import com.fuji.xiaoji.web.HomeWebViewClient
import com.fuji.xiaoji.websocket.ServerEndpointSettings
import com.fuji.xiaoji.websocket.ServerDeviceTokenClient
import com.fuji.xiaoji.websocket.VehiclePlateBinding
import timber.log.Timber

/** 启动页仅承载 H5；原生控制入口由本地页面的最小 Bridge 打开。 */
class MainActivity : AppHostActivity() {
    private lateinit var webView: WebView
    private lateinit var page: HomePagePolicy
    private var bridgeHost: HomeBridgeHost? = null
    private var webDisposed = false
    private var rendererRecoveries = 0
    private val homeTokenClient by lazy { ServerDeviceTokenClient(onToken = VehiclePlateBinding::schedule) }
    private var homeTokenBaseUrl: String? = null
    private var homeLoadJob: Job? = null
    private var updateProgressJob: Job? = null
    private var voicePanelJob: Job? = null
    private var voicePanelBackCallback: OnBackPressedCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (permissionGateBlocked) return
        rendererRecoveries = savedInstanceState?.getInt("home.rendererRecoveries") ?: 0
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // 先注册网页返回，再绑定语音浮层；后注册的浮层回调优先消费返回键。
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 地址切换会重建 WebView，始终使用当前实例；权限拦截或销毁后不访问它。
                if (!permissionGateBlocked && !webDisposed && ::webView.isInitialized && webView.canGoBack()) {
                    webView.goBack()
                    return
                }
                // 无历史时交回系统，保留根 Activity 的默认返回行为，并避免递归调用自身。
                isEnabled = false
                try {
                    onBackPressedDispatcher.onBackPressed()
                } finally {
                    isEnabled = true
                }
            }
        })
        updateHomeWindowOrientation(isInMultiWindowMode, "create")
        createHomeWebView(savedInstanceState)
        // 保留原首页启动顺序，与 WebView 生命周期分离。
        startHomeServices(savedInstanceState)
    }

    // 分屏只改变主窗口尺寸，不必重建正在加载或已登录的 WebView。
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        if (permissionGateBlocked || isFinishing || isDestroyed) return
        updateHomeWindowOrientation(isInMultiWindowMode, "modeChanged")
        updateHomeWindowLayout(isInMultiWindowMode)
    }

    private fun updateHomeWindowOrientation(split: Boolean, reason: String) {
        val target = if (split || BuildConfig.FLAVOR == "driver") {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        val before = requestedOrientation
        var error = "none"
        if (before != target) {
            try {
                requestedOrientation = target
            } catch (e: RuntimeException) {
                // 厂商系统可能拒绝方向请求；不影响首页继续运行。
                error = e.javaClass.simpleName
            }
        }
        Timber.i(
            "HomeWindowOrientation reason=%s multiWindow=%s before=%d target=%d after=%d configOrientation=%d error=%s",
            reason, split, before, target, requestedOrientation, resources.configuration.orientation, error,
        )
    }

    private fun updateHomeWindowLayout(split: Boolean = isInMultiWindowMode) {
        val bar = findViewById<View>(R.id.home_action_bar) ?: return
        // 分屏仅收紧工具栏留白，保留按钮原有 48dp 的点击区域。
        val verticalPadding = if (split) 4 else 12
        val minHeight = if (split) 56 else 72
        fun dp(value: Int) = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), bar.resources.displayMetrics,
        ).roundToInt()
        bar.minimumHeight = dp(minHeight)
        bar.setPaddingRelative(bar.paddingStart, dp(verticalPadding), bar.paddingEnd, dp(verticalPadding))
    }

    private fun observeHomeWindowLayout(root: View, web: WebView) {
        var lastGeometry: String? = null
        val report = Runnable {
            if (!root.isAttachedToWindow || web.width == 0 || web.height == 0) return@Runnable
            fun frame(view: View): String {
                val pos = IntArray(2)
                view.getLocationOnScreen(pos)
                return "${pos[0]},${pos[1]}+${view.width}x${view.height}"
            }
            fun bounds(rect: android.graphics.Rect) =
                "${rect.left},${rect.top}+${rect.width()}x${rect.height()}"
            val decor = window.decorView
            val windowFrame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                bounds(windowManager.currentWindowMetrics.bounds)
            } else frame(decor)
            // Maximum metrics 是同一显示器的最大窗口参考，不代表分屏槽位。
            val maxWindow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                bounds(windowManager.maximumWindowMetrics.bounds)
            } else "n/a"
            val bar = findViewById<View>(R.id.home_action_bar)
            val geometry = "multiWindow=$isInMultiWindowMode requested=$requestedOrientation " +
                "configOrientation=${resources.configuration.orientation} window=$windowFrame maxWindow=$maxWindow " +
                "decor=${frame(decor)} root=${frame(root)} web=${frame(web)} " +
                "bar=${bar?.let { frame(it) } ?: "n/a"} " +
                "padding=${root.paddingLeft},${root.paddingTop},${root.paddingRight},${root.paddingBottom}"
            if (geometry != lastGeometry) {
                lastGeometry = geometry
                Timber.i("HomeWindow %s", geometry)
            }
        }
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            root.removeCallbacks(report)
            root.post(report)
        }
        root.addOnLayoutChangeListener(listener)
        web.addOnLayoutChangeListener(listener)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createHomeWebView(savedInstanceState: Bundle?) {
        page = HomePageSettings.page(this)
        val entryUrl = page.entryUrl
        val tokenBaseUrl = if (page.bridgeEnabled) null else ServerEndpointSettings.httpUrl(this)
        homeTokenBaseUrl = tokenBaseUrl
        webDisposed = false
        setContentView(R.layout.activity_main)
        if (BuildConfig.PRODUCTION) {
            findViewById<View>(R.id.home_settings_container)
                .updateLayoutParams<ViewGroup.MarginLayoutParams> { marginStart = 0 }
        }
        findViewById<View>(R.id.home_native_settings).apply {
            setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
        }
        findViewById<View>(R.id.home_manual_wake).apply {
            if (BuildConfig.PRODUCTION) {
                visibility = View.GONE
            } else {
                setOnClickListener {
                    VoiceController.wakeManually { reason ->
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this@MainActivity, reason, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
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
        updateHomeWindowLayout()
        observeHomeWindowLayout(root, webView)
        val provider = WebView.getCurrentWebViewPackage()
        Timber.i("H5 WebView provider=%s version=%s sdk=%d local=%s",
            provider?.packageName, provider?.versionName, android.os.Build.VERSION.SDK_INT, page.bridgeEnabled)
        webView.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                if (page.bridgeEnabled) {
                    val safe = com.fuji.foundation.log.DiagnosticArchive.redact(message.message(), emptyList()).take(2000)
                    Timber.tag("HomeJs").i("level=%s source=%s line=%d message=%s",
                        message.messageLevel(), message.sourceId().substringAfterLast('/').substringBefore('?'),
                        message.lineNumber(), safe)
                }
                return true
            }
        }
        val currentWebView = webView
        val loading = findViewById<View>(R.id.home_loading)
        val errorPanel = findViewById<View>(R.id.home_load_error)
        val errorText = findViewById<TextView>(R.id.home_load_error_text)
        fun loadEntry() {
            if (homeLoadJob?.isActive == true) return
            errorPanel.visibility = View.GONE
            if (tokenBaseUrl == null) {
                currentWebView.loadUrl(entryUrl)
                return
            }
            loading.visibility = View.VISIBLE
            homeLoadJob = lifecycleScope.launch {
                try {
                    val url = runInterruptible(Dispatchers.IO) {
                        val equipCode = AppDeviceIdentity.equipCode(this@MainActivity)
                        homeTokenClient.fetchHomeUrl(entryUrl, tokenBaseUrl, equipCode, BuildConfig.VERSION_NAME)
                    }
                    if (webView === currentWebView && !webDisposed && !isFinishing &&
                        entryUrl == HomePageSettings.page(this@MainActivity).entryUrl &&
                        tokenBaseUrl == ServerEndpointSettings.httpUrl(this@MainActivity)
                    ) currentWebView.loadUrl(url)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.w("首页令牌获取失败：类型=%s", error.javaClass.simpleName)
                    errorText.setText(R.string.home_token_load_failed)
                    errorPanel.visibility = View.VISIBLE
                } finally {
                    loading.visibility = View.GONE
                }
            }
        }
        findViewById<View>(R.id.home_load_retry).setOnClickListener { loadEntry() }
        findViewById<View>(R.id.home_load_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = if (page.bridgeEnabled) android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                else android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true)
            // 本地模式完全禁止网络回退，所有内容必须由 AssetLoader 提供。
            blockNetworkLoads = page.bridgeEnabled
        }
        if (page.bridgeEnabled) {
            bridgeHost = HomeBridgeHost(this, webView)
            webView.addJavascriptInterface(bridgeHost!!.transport, HomeBridge.NAME)
        }
        webView.webViewClient = HomeWebViewClient(this, page,
            pageStarted = {
                if (webView === currentWebView && !webDisposed) {
                    errorPanel.visibility = View.GONE
                    bridgeHost?.pageStarted()
                }
            },
            navigationNotice = { message ->
                if (webView === currentWebView && !webDisposed && !isDestroyed) {
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
            },
            pageError = { reason ->
                if (webView === currentWebView && !webDisposed && !isDestroyed) {
                    Timber.w("首页加载失败：%s", reason)
                    errorText.text = reason
                    errorPanel.visibility = View.VISIBLE
                }
            },
            rendererGone = {
                Timber.w("首页渲染进程退出，重建次数=%d", rendererRecoveries)
                disposeWebView()
                if (rendererRecoveries++ == 0) window.decorView.post { if (!isFinishing && !isDestroyed) recreate() }
                else {
                    val retry = android.widget.Button(this).apply {
                        text = "页面异常，点击重新加载"
                        setOnClickListener { rendererRecoveries = 0; recreate() }
                    }
                    root.addView(retry)
                }
            },
        )
        if (HomePageSettings.url(this).isNotBlank() && page.bridgeEnabled) {
            Timber.w("首页远程 URL 未通过 HTTP/HTTPS 地址校验，使用本地 Mock")
        }
        val webState = savedInstanceState?.takeIf { page.bridgeEnabled && it.getString(STATE_SOURCE) == entryUrl }
            ?.getBundle(STATE_WEB)
        if (webState == null || webView.restoreState(webState) == null) {
            loadEntry()
        }
        bindVoicePanel(root)
        bindUpdateProgress()
    }

    private fun bindUpdateProgress() {
        // 首页重建或进入后台时取消旧 UI 的轮询，不影响实际下载/安装。
        updateProgressJob?.cancel()
        if (BuildConfig.FLAVOR != "xiaoji" || !UpdateManager.isAutomaticUpdateEnabled()) return
        val settings = findViewById<View>(R.id.home_native_settings)
        val ring = findViewById<CircularProgressIndicator>(R.id.home_update_ring)
        val status = findViewById<TextView>(R.id.home_update_status)
        fun render(state: AutomaticUpdateProgress) {
            if (state == AutomaticUpdateProgress.Idle) {
                ring.visibility = View.GONE
                status.visibility = View.GONE
                settings.contentDescription = getString(R.string.home_native_settings)
                return
            }
            val percent = when (state) {
                AutomaticUpdateProgress.Ready -> 100
                is AutomaticUpdateProgress.Downloading -> state.percent
                else -> null
            }
            val failed = state == AutomaticUpdateProgress.DownloadFailed
            val indeterminate = percent == null
            // Material 不支持在可见时直接切换确定/不确定进度模式。
            if (ring.isIndeterminate != indeterminate) {
                ring.visibility = View.GONE
                ring.isIndeterminate = indeterminate
            }
            if (percent != null) ring.setProgressCompat(percent, ring.visibility == View.VISIBLE)
            ring.visibility = if (failed) View.GONE else View.VISIBLE
            status.text = when {
                state == AutomaticUpdateProgress.Installing -> getString(R.string.home_update_installing)
                state == AutomaticUpdateProgress.Verifying -> getString(R.string.home_update_verifying)
                state == AutomaticUpdateProgress.Ready -> getString(R.string.home_update_ready)
                failed -> getString(R.string.home_update_download_failed)
                state is AutomaticUpdateProgress.Downloading && state.paused ->
                    getString(R.string.home_update_paused)
                percent == null -> getString(R.string.home_update_downloading_unknown)
                else -> getString(R.string.home_update_downloading, percent)
            }
            status.visibility = View.VISIBLE
            settings.contentDescription = getString(R.string.home_settings_update_description, status.text)
        }
        updateProgressJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var previous: AutomaticUpdateProgress? = null
                while (isActive) {
                    val state = UpdateManager.automaticUpdateProgress(this@MainActivity)
                    if (state != previous) {
                        render(state)
                        previous = state
                    }
                    delay(if (state is AutomaticUpdateProgress.Downloading || state == AutomaticUpdateProgress.Verifying ||
                        state == AutomaticUpdateProgress.Installing) 350L else 1000L)
                }
            }
        }
    }

    /** 复用原生唤醒动画，直接叠在首页上，避免额外 Activity 让 WebView 进入后台。 */
    private fun bindVoicePanel(root: ViewGroup) {
        // 地址切换会替换整个根布局，先解除旧布局的监听及返回键处理。
        voicePanelJob?.cancel()
        voicePanelBackCallback?.remove()
        voicePanelJob = null
        voicePanelBackCallback = null
        if (!page.bridgeEnabled) return
        var panelView: View? = null
        var binder: VoicePanelBinder? = null
        val backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = VoiceController.cancelPanel()
        }
        voicePanelBackCallback = backCallback
        onBackPressedDispatcher.addCallback(this, backCallback)
        voicePanelJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VoiceController.panel.collect { state ->
                        backCallback.isEnabled = state != null
                        if (state == null) {
                            panelView?.let { root.removeView(it) }
                            panelView = null
                            binder = null
                        } else {
                            if (panelView == null) {
                                val view = layoutInflater.inflate(R.layout.activity_voice_panel, root, false)
                                panelView = view
                                binder = VoicePanelBinder(view) { VoiceController.cancelPanel() }
                                root.addView(view)
                            }
                            binder?.level = VoiceController.level.value
                            binder?.render(state)
                        }
                    }
                }
                launch { VoiceController.level.collect { binder?.level = it } }
            }
        }
    }

    override fun onHomeForeground() {
        if (!permissionGateBlocked && ::webView.isInitialized && !webDisposed) {
            UpdateManager.checkAndPrompt(this)
        }
    }

    override fun onResume() {
        super.onResume()
        if (permissionGateBlocked || !::webView.isInitialized) return
        if (page.entryUrl != HomePageSettings.page(this).entryUrl ||
            homeTokenBaseUrl?.let { it != ServerEndpointSettings.httpUrl(this) } == true
        ) {
            // 地址变化时重新加载，避免继续使用旧页面的 Bridge、历史或令牌。
            disposeWebView()
            rendererRecoveries = 0
            createHomeWebView(null)
        }
        bridgeHost?.visibility(true)
        if (::webView.isInitialized && !webDisposed) webView.onResume()
    }

    override fun onNewIntent(intent: Intent) {
        Timber.tag("HikCamera").i("stage=home_new_intent task=%d flags=0x%s", taskId, intent.flags.toString(16))
        super.onNewIntent(intent)
    }

    override fun onPause() {
        bridgeHost?.visibility(false)
        if (::webView.isInitialized && !webDisposed) webView.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("home.rendererRecoveries", rendererRecoveries)
        // 远程首页会重新获取令牌，避免将带 token 的历史写入 Activity 状态。
        if (::page.isInitialized && page.bridgeEnabled && ::webView.isInitialized && !webDisposed) {
            outState.putString(STATE_SOURCE, page.entryUrl)
            outState.putBundle(STATE_WEB, Bundle().also { webView.saveState(it) })
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        disposeWebView()
        super.onDestroy()
    }

    private fun disposeWebView() {
        updateProgressJob?.cancel()
        updateProgressJob = null
        if (webDisposed || !::webView.isInitialized) return
        webDisposed = true
        homeLoadJob?.cancel()
        homeLoadJob = null
        // 不调用全局 pauseTimers，也不停止语音服务。
        bridgeHost?.destroy()
        bridgeHost = null
        webView.stopLoading()
        webView.removeJavascriptInterface(HomeBridge.NAME)
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.webViewClient = android.webkit.WebViewClient()
        webView.webChromeClient = null
        webView.removeAllViews()
        webView.destroy()
    }

    companion object {
        private const val STATE_WEB = "home.web"
        private const val STATE_SOURCE = "home.source"
    }
}
