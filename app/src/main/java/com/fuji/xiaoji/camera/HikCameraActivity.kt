package com.fuji.xiaoji.camera

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.fuji.xiaoji.permission.PermissionGuardActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 海康车载摄像头预览：总览（四合一）/ 视频1~4（裁剪象限）/ 重连，带日志面板和一键导出，
 * 方便在只能远程装包、没有 adb 的真机上排查。
 */
class HikCameraActivity : PermissionGuardActivity() {

    private lateinit var cameraView: HikCameraView
    private lateinit var status: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var logText: TextView
    private val modeButtons = mutableMapOf<CameraMode, MaterialButton>()

    private var ownsCamera = false
    private var commandToken = 0L
    internal var streamPolicy = CameraPreviewDiagnosticTrial.Mode.FIXED
        private set
    private var foreground = false
    private var activeSurface: Surface? = null
    private var modeStartFrames = 0L
    private var streamingFrameSeen = false
    private var streamId = "-"
    private var sampleRevision = 0L
    private var frameSampler: CameraPreviewFrameSampler? = null
    private var autoRetryScheduled = false
    private val retryAutoSample = Runnable {
        autoRetryScheduled = false
        sampleCurrentMode(manualBound = false)
    }
    private var frameWaitStart = 0L
    private var waitReported = false
    private var inventoryReport = "尚未检测；实际摄像头数量未知。"
    private var inventoryRunning = false

    private val logListener: () -> Unit = {
        logText.removeCallbacks(refreshLog)
        logText.postDelayed(refreshLog, 200)
    }
    private val refreshLog = Runnable {
        if (logScroll.visibility == View.VISIBLE) {
            logText.text = HikLog.snapshot()
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }
    private val ticker = object : Runnable {
        override fun run() {
            updateStatus()
            status.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (permissionGateBlocked) {
            val token = intent.getLongExtra(CameraPreviewController.EXTRA_TOKEN, -1)
            CameraPreviewController.pageLog(token, "page_blocked", "reason=permission_gate")
            return
        }
        commandToken = intent.getLongExtra(CameraPreviewController.EXTRA_TOKEN, -1)
        val requestedMode = CameraPreviewController.attach(this, commandToken)
        if (requestedMode == null) { finish(); return }
        streamPolicy = CameraPreviewController.diagnosticModeFor(commandToken) ?: CameraPreviewDiagnosticTrial.Mode.FIXED
        ownsCamera = true
        setContentView(R.layout.activity_hik_camera)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        cameraView = findViewById(R.id.camera_view)
        status = findViewById(R.id.camera_status)
        logScroll = findViewById(R.id.camera_log_scroll)
        logText = findViewById(R.id.camera_log)
        setupControls(findViewById(R.id.camera_controls))

        HikLog.i("===== 打开海康摄像头页面 v${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) =====")
        HikCameraSource.environment(this).lines().forEach { HikLog.i(it) }
        Camera2Source.ids(this).let { HikLog.i("Camera2 设备: ${it.joinToString()}") }

        cameraView.diagnosticsEnabled = { activeDiagnosticMode() != null }
        if (streamPolicy != CameraPreviewDiagnosticTrial.Mode.LIVE) {
            // 按相机支持的尺寸建流，避免横屏窗口的宽高影响取流。旧版协商仅用于现场对照。
            cameraView.prepareForTexturePreview()
            lifecycleScope.launch {
                val size = withContext(Dispatchers.IO) { Camera2Source.directPreviewSize(applicationContext) }
                if (isFinishing || isDestroyed) return@launch
                cameraView.enableTexturePreview(true, size)
            }
        } else cameraView.enableTexturePreview(true)
        cameraView.previewSurfaceChanged = ::syncSurface
        applyRequestedMode(requestedMode)
    }

    /** 本页缓冲区选择保持不变，只有采集窗口内才追加诊断或读取纹理。 */
    private fun activeDiagnosticMode(): CameraPreviewDiagnosticTrial.Mode? =
        CameraPreviewController.diagnosticModeFor(commandToken)?.takeIf { it == streamPolicy }

    private fun syncSurface() {
        val target = cameraView.previewSurface?.takeIf { foreground && it.isValid }
        if (target === activeSurface) return
        activeSurface = target
        modeStartFrames = cameraView.shownCount
        if (target == null) {
            stopFrameSampler("surface_detached")
            pageLog("surface_detached", "foreground=$foreground frames=${cameraView.shownCount}")
            cameraView.onNextTextureFrame = null
            Camera2Source.stop()
            streamId = "-"
        } else {
            Camera2Source.resetStats()
            val capture = CameraTrace()
            streamId = capture.id
            val bufferSize = cameraView.textureBufferSize
            val size = bufferSize ?: Camera2Source.preferredPreviewSize
            val diagnostics = activeDiagnosticMode() != null
            pageLog("surface_attached", "view=${cameraView.width}x${cameraView.height} buffer=${bufferSize ?: "系统协商"}")
            val fallback: ((String) -> Unit)? = if (bufferSize == null) null else { reason ->
                runOnUiThread {
                    if (foreground && !isFinishing && !isDestroyed && activeSurface === target &&
                        target.isValid && streamId == capture.id) {
                        pageLog("buffer_fallback", "requested=$bufferSize reason=$reason retry=system")
                        cameraView.retryWithNegotiatedBuffer()
                    }
                }
            }
            Camera2Source.start(this, Camera2Source.OVERVIEW_ID, size.width, size.height, target, capture, diagnostics, fallback)
            observeNextFrame(newStream = true)
        }
        updateStatus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val requestedPage = intent.getLongExtra(CameraPreviewController.EXTRA_TOKEN, -1)
        // 模式和计时已由控制器处理；此处只记录系统实际把请求交给了哪个实例。
        CameraPreviewController.pageLog(commandToken, "preview_new_intent",
            "requestedPage=$requestedPage ownsCamera=$ownsCamera task=$taskId display=${window.decorView.display?.displayId}")
    }

    override fun onStart() {
        super.onStart()
        if (!ownsCamera) return
        foreground = true
        if (!BuildConfig.PRODUCTION) HikLog.addListener(logListener)
        syncSurface()
        status.post(ticker)
    }

    override fun onStop() {
        if (ownsCamera) {
            foreground = false
            status.removeCallbacks(ticker)
            HikLog.removeListener(logListener)
            syncSurface()
            CameraPreviewController.alarmPageStopped(this)
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (permissionGateBlocked) return
        if (ownsCamera) CameraPreviewController.update(this, visible = true)
    }

    override fun onPause() {
        if (ownsCamera) CameraPreviewController.update(this, visible = false)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (ownsCamera) CameraPreviewController.windowFocusChanged(this, hasFocus)
    }

    override fun onDestroy() {
        if (!ownsCamera) {
            CameraPreviewController.detach(this, commandToken)
            super.onDestroy()
            return
        }
        cameraView.onNextTextureFrame = null
        stopFrameSampler("page_destroyed")
        cameraView.previewSurfaceChanged = null
        cameraView.diagnosticsEnabled = null
        cameraView.release()
        CameraPreviewController.detach(this, commandToken)
        super.onDestroy()
    }

    private fun setupControls(container: LinearLayout) {
        CameraMode.entries.forEach { mode ->
            modeButtons[mode] = addButton(container, mode.label) {
                CameraPreviewController.autoCapture.clear(commandToken)
                selectMode(mode)
            }
        }
        if (!BuildConfig.PRODUCTION) {
            addButton(container, "⋯") { showDebugMenu() }
        }
    }

    /** 调试入口收进一个菜单，底部保持 总览 / 摄像头1~4 五个按钮。 */
    private fun showDebugMenu() {
        // 注意：不要枚举 0~5 号相机。这台车机上未接入的通道会让 v4l2 STREAMON 死循环并拖垮 cameraserver，
        // 只能使用 100 号（车机自带预览也用这一路）。
        val probe = CameraCommandProbe.active
        val items = mutableListOf("重连", "Camera2 通道检测", "摄像头通道检测", "日志面板", "导出日志")
        if (probe != null) items.addAll(listOf("模拟指令", "保存当前画面"))
        MaterialAlertDialogBuilder(this)
            .setTitle("调试")
            .setItems(items.toTypedArray()) { _, index ->
                when (index) {
                    0 -> reconnect()
                    1 -> showCamera2Report()
                    2 -> inspectCameras()
                    3 -> toggleLog()
                    4 -> export()
                    5 -> MaterialAlertDialogBuilder(this).setTitle("模拟 operate_camera")
                        .setItems(CameraCommandProbe.actions.map { it.label }.toTypedArray()) { _, i ->
                            probe?.submit(CameraCommandProbe.actions[i])
                        }.show()
                    6 -> probe?.let { cameraView.captureObservation(it.evidence) }
                }
            }
            .show()
    }

    private fun reconnect() {
        activeSurface = null
        syncSurface()
    }

    private fun showCamera2Report() {
        val report = Camera2Source.describe(this)
        HikLog.i("Camera2 通道检测: $report")
        MaterialAlertDialogBuilder(this)
            .setTitle("Camera2 通道检测")
            .setView(ScrollView(this).apply {
                addView(TextView(this@HikCameraActivity).apply {
                    text = report
                    setTextIsSelectable(true)
                    setPadding(dp(20), dp(12), dp(20), dp(12))
                })
            })
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun addButton(container: LinearLayout, label: String, onClick: () -> Unit): MaterialButton =
        MaterialButton(this).apply {
            text = label
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener { onClick() }
            container.addView(
                this,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                },
            )
        }

    fun applyFullscreenControls() {
        if (!ownsCamera || isFinishing) return
        val fullscreen = CameraPreviewController.fullscreen
        findViewById<View>(R.id.camera_control_bar).visibility = if (fullscreen) View.GONE else View.VISIBLE
        if (fullscreen) logScroll.visibility = View.GONE
        status.visibility = if (fullscreen && CameraPreviewController.state.value.frameReady) View.GONE else View.VISIBLE
    }

    fun applyRequestedMode(mode: CameraMode) {
        if (!ownsCamera || isFinishing) return
        applyFullscreenControls()
        if (foreground && Camera2Source.lastError != "-") reconnect()
        selectMode(mode, CameraPreviewController.state.value.wholeInput)
    }

    private fun selectMode(mode: CameraMode, wholeInput: Boolean = false) {
        modeStartFrames = cameraView.shownCount
        CameraPreviewController.selected(this, mode, wholeInput)
        cameraView.mode = CameraPreviewController.state.value.renderMode
        pageLog("mode_applied", "wholeInput=$wholeInput baseline=$modeStartFrames")
        observeNextFrame()
        modeButtons.forEach { (m, button) ->
            button.alpha = if (m == mode) 1f else 0.55f
        }
        updateStatus()
    }

    private fun toggleLog() {
        val show = logScroll.visibility != View.VISIBLE
        logScroll.visibility = if (show) View.VISIBLE else View.GONE
        if (show) refreshLog.run()
    }

    private fun inspectCameras() {
        if (inventoryRunning) {
            Toast.makeText(this, "正在检测，请稍候…", Toast.LENGTH_SHORT).show()
            return
        }
        inventoryRunning = true
        inventoryReport = "正在检测；上次结果已失效。"
        Toast.makeText(this, "正在查询摄像头通道…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                inventoryReport = HikCameraInventory.query(applicationContext)
                if (!isFinishing && !isDestroyed) {
                    val reportView = TextView(this@HikCameraActivity).apply {
                        text = "$inventoryReport\n\n业务预览：Camera2 设备 100，四个象限共用合成帧。\n检测结果已加入日志，可点「导出」。"
                        setTextIsSelectable(true)
                        setPadding(dp(20), dp(12), dp(20), dp(12))
                    }
                    MaterialAlertDialogBuilder(this@HikCameraActivity)
                        .setTitle("摄像头检测")
                        .setView(ScrollView(this@HikCameraActivity).apply { addView(reportView) })
                        .setPositiveButton("知道了", null)
                        .show()
                }
            } finally {
                inventoryRunning = false
            }
        }
    }

    private fun export() {
        Toast.makeText(this, "正在收集日志…", Toast.LENGTH_SHORT).show()
        val statusText = buildStatusReport()
        val frame = cameraView.previewBitmap()
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) {
                try {
                    HikLogExporter.collect(applicationContext, statusText, frame)
                } finally {
                    frame?.recycle()
                }
            }
            runCatching { HikLogExporter.share(this@HikCameraActivity, files) }
                .onFailure {
                    HikLog.e("分享日志失败", it)
                    Toast.makeText(this@HikCameraActivity, "分享失败，日志在 ${HikLogExporter.exportDir(applicationContext)}", Toast.LENGTH_LONG).show()
                }
        }
    }

    private fun buildStatusReport(): String = buildString {
        appendLine("App: ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) debug=${BuildConfig.DEBUG}")
        appendLine(HikCameraSource.environment(this@HikCameraActivity))
        appendLine("通道: ${CameraPreviewController.state.value.mode.label} 取景: ${cameraView.mode.label} 视图: ${cameraView.width}x${cameraView.height}")
        appendLine("Camera2: ${Camera2Source.statsLine()} UI更新=${cameraView.shownCount}")
        appendLine("Camera2 设备: ${Camera2Source.ids(this@HikCameraActivity).joinToString()}")
        appendLine("摄像头检测（手动查询快照）：\n$inventoryReport")
    }

    private fun pageLog(stage: String, details: String) {
        CameraPreviewController.pageLog(commandToken, stage, "mode=${CameraPreviewController.state.value.mode} renderMode=${cameraView.mode} streamId=$streamId $details")
    }

    private fun observeNextFrame(newStream: Boolean = false) {
        if (frameSampler?.isForCurrentPreview() == false) stopFrameSampler("mode_or_stream_replaced")
        frameWaitStart = SystemClock.elapsedRealtime()
        waitReported = false
        streamingFrameSeen = false
        val surface = activeSurface ?: return
        val sampler = armFrameSampler(surface, manualBound = true)
        if (newStream) sampler?.scheduleOpening()
        cameraView.onNextTextureFrame = {
            val producer = if (activeDiagnosticMode() != null) " producerTransform=${cameraView.producerTransform()}" else ""
            pageLog("first_texture_update", "frames=${cameraView.shownCount} " +
                "streaming=${Camera2Source.streaming} waitMs=${SystemClock.elapsedRealtime() - frameWaitStart}$producer")
            confirmStreamingFrame()
        }
    }

    /** 对已经显示的同一画面采下一帧，保留在途的首帧就绪回调和报警计时。 */
    internal fun sampleCurrentMode(manualBound: Boolean) {
        val surface = activeSurface ?: return
        if (armFrameSampler(surface, manualBound) == null) return
        if (cameraView.onNextTextureFrame == null) cameraView.onNextTextureFrame = ::confirmStreamingFrame
    }

    private fun confirmStreamingFrame() {
        if (activeSurface == null) return
        if (Camera2Source.streaming) {
            frameSampler?.onFirstTextureUpdate()
            if (!streamingFrameSeen) {
                streamingFrameSeen = true
                updateStatus()
            }
        } else {
            // 恢复前台时首个纹理可能来自旧流，等本次建流后再采图、报告就绪。
            cameraView.onNextTextureFrame = ::confirmStreamingFrame
        }
    }

    private fun armFrameSampler(surface: Surface, manualBound: Boolean): CameraPreviewFrameSampler? {
        if (!foreground || isFinishing || !surface.isValid) return null
        val mode = cameraView.mode
        val state = CameraPreviewController.state.value
        val automatic = CameraPreviewController.autoCapture
        val request = automatic.current?.takeIf {
            it.picture.page == commandToken && it.picture.mode == state.mode && it.picture.renderMode == mode
        }
        val trial = activeDiagnosticMode()
        if (trial == null) {
            if (request == null || !automatic.acquire(request, streamId, SystemClock.elapsedRealtime(), ::retryAfterBurst)) return null
        } else if (!manualBound) return null
        stopFrameSampler("sampling_replaced")
        val revision = ++sampleRevision
        val event = "$streamId-$revision"
        val kind = if (trial == null) "automatic" else "manual"
        val details = "page=$commandToken streamId=$streamId mode=${state.mode} renderMode=$mode capture=$kind " +
            "signal=${request?.picture?.signal ?: "-"} triggerId=${request?.traceId ?: "-"} triggerElapsedMs=${request?.triggerElapsedMs} " +
            "trial=$trial revision=$revision " +
            "column=${mode.column} row=${mode.row} command=${CameraPreviewController.commandSource} " +
            "version=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) build=${BuildConfig.BUILD_COMMIT}"
        val sampler = CameraPreviewFrameSampler(cameraView, window, surface, event, details, automatic = trial == null) {
            val matches = if (trial == null) automatic.current?.picture == request?.picture else activeDiagnosticMode() == trial
            foreground && !isFinishing && matches && sampleRevision == revision && activeSurface === surface &&
                cameraView.previewSurface === surface && cameraView.mode == mode
        }
        frameSampler = sampler
        pageLog("evidence_armed", "event=$event capture=$kind trial=$trial signal=${request?.picture?.signal} triggerId=${request?.traceId}")
        return sampler
    }

    private fun stopFrameSampler(reason: String) {
        if (autoRetryScheduled) {
            cameraView.removeCallbacks(retryAutoSample)
            autoRetryScheduled = false
        }
        frameSampler?.stop(reason)
        frameSampler = null
    }

    private fun retryAfterBurst(delayMs: Long) {
        // 额度恢复时只看仍在显示的最新画面，快速切换不会积压任务。
        if (!autoRetryScheduled) autoRetryScheduled = cameraView.postDelayed(retryAutoSample, delayMs)
    }

    /** 只认本次 Surface 和模式基线之后的帧；切流或切象限时基线都会重置。 */
    internal fun currentFrameAgeMs(): Long? {
        val surface = activeSurface ?: return null
        if (!surface.isValid || surface !== cameraView.previewSurface || !Camera2Source.streaming ||
            !streamingFrameSeen || cameraView.shownCount <= modeStartFrames) return null
        return SystemClock.elapsedRealtime() - cameraView.lastShownAt
    }

    private fun updateStatus() {
        val ready = currentFrameAgeMs()?.let { it < FRAME_FRESH_MS } == true
        val error = Camera2Source.lastError.takeIf { activeSurface != null && it != "-" }
        if (foreground && !waitReported && !ready && SystemClock.elapsedRealtime() - frameWaitStart >= 5_000) {
            waitReported = true
            pageLog("frame_wait", "surface=${activeSurface != null} streaming=${activeSurface != null && Camera2Source.streaming} frames=${cameraView.shownCount} " +
                "baseline=$modeStartFrames error=${error ?: "-"}")
        }
        if (ready && !CameraPreviewController.state.value.frameReady && activeDiagnosticMode() != null) {
            pageLog("texture_ready", "producerTransform=${cameraView.producerTransform()}")
        }
        CameraPreviewController.previewStatus(this, ready, error)
        status.text = when {
            error != null -> error
            !BuildConfig.PRODUCTION -> "${CameraPreviewController.state.value.mode.label} | ${Camera2Source.statsLine()} | UI更新=${cameraView.shownCount}"
            ready -> CameraPreviewController.state.value.mode.label
            else -> "等待摄像头新画面"
        }
        status.visibility = if (CameraPreviewController.fullscreen && ready && error == null) View.GONE else View.VISIBLE
        status.setTextColor(if (ready) Color.WHITE else Color.YELLOW)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
