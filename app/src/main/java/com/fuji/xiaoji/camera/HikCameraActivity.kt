package com.fuji.xiaoji.camera

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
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
    private var supported = false
    private var startedAt = 0L
    private var noFrameWarned = 0
    private var modeStartFrames = 0L
    private var lastSampleAt = 0L
    private var lastHealth = ""
    private var lastStatsAt = 0L
    private var lastStatsCallbacks = 0L
    private var lastStatsDelivered = 0L
    private var callbackFps = 0f
    private var displayFps = 0f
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
        if (permissionGateBlocked) return
        commandToken = intent.getLongExtra(CameraPreviewController.EXTRA_TOKEN, -1)
        val requestedMode = CameraPreviewController.attach(this, commandToken)
        if (requestedMode == null) { finish(); return }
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

        HikCameraSource.sink = cameraView
        supported = HikCameraSource.start(this)
        startedAt = SystemClock.elapsedRealtime()
        if (!supported) {
            Toast.makeText(this, "当前设备不支持海康摄像头（需要 Android 11+ 的海康车载终端）", Toast.LENGTH_LONG).show()
        }
        selectMode(requestedMode)
        if (!supported) CameraPreviewController.update(this, error = "UNSUPPORTED_DEVICE")
    }

    override fun onStart() {
        super.onStart()
        if (!ownsCamera) return
        HikLog.i("业务预览 onStart")
        if (!BuildConfig.PRODUCTION) HikLog.addListener(logListener)
        status.post(ticker)
    }

    override fun onStop() {
        super.onStop()
        if (!ownsCamera) return
        HikLog.i("业务预览 onStop | UI更新=${cameraView.shownCount}")
        if (!BuildConfig.PRODUCTION) HikLog.removeListener(logListener)
        status.removeCallbacks(ticker)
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

    override fun onDestroy() {
        if (!ownsCamera) {
            CameraPreviewController.detach(this, commandToken)
            super.onDestroy()
            return
        }
        HikLog.i("关闭海康摄像头页面: ${HikCameraSource.statsLine()}")
        if (HikCameraSource.sink === cameraView) HikCameraSource.sink = null
        HikCameraSource.stop()
        cameraView.release()
        CameraPreviewController.detach(this, commandToken)
        super.onDestroy()
    }

    private fun setupControls(container: LinearLayout) {
        CameraCommandProbe.active?.let { probe ->
            addButton(container, "模拟指令") {
                val actions = CameraCommandProbe.actions
                MaterialAlertDialogBuilder(this).setTitle("模拟 operate_camera")
                    .setItems(actions.map { it.label }.toTypedArray()) { _, index -> probe.submit(actions[index]) }
                    .show()
            }
            lateinit var layer: MaterialButton
            layer = addButton(container, "看底层直显") {
                cameraView.inspectSurface(!cameraView.inspectingSurface)
                layer.text = if (cameraView.inspectingSurface) "返回业务画面" else "看底层直显"
            }
            addButton(container, "记录画面") {
                val choices = arrayOf("画面正确且在动", "方向不符", "黑屏", "画面定格")
                MaterialAlertDialogBuilder(this).setTitle("现场看到的画面")
                    .setItems(choices) { _, index ->
                        cameraView.captureObservation(probe.evidence)
                        HikLog.i("[${CameraPreviewController.commandSource}] 现场观察=${choices[index]} 底层直显=${cameraView.inspectingSurface} 模式=${cameraView.mode} UI更新=${cameraView.shownCount}")
                    }.show()
            }
        }
        CameraMode.entries.forEach { mode ->
            modeButtons[mode] = addButton(container, mode.label) { selectMode(mode) }
        }
        addButton(container, "重连") { HikCameraSource.reconnect() }
        if (!BuildConfig.PRODUCTION) {
            addButton(container, "摄像头检测") { inspectCameras() }
            addButton(container, "日志") { toggleLog() }
            addButton(container, "导出") { export() }
        }
        addButton(container, "退出") { finish() }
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

    fun applyRequestedMode(mode: CameraMode) {
        if (ownsCamera && !isFinishing) selectMode(mode)
    }

    private fun selectMode(mode: CameraMode) {
        modeStartFrames = cameraView.shownCount
        cameraView.mode = mode
        CameraPreviewController.selected(this, mode)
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
                        text = "$inventoryReport\n\n当前预览：Camera01 合成帧；视频 1～4 为象限裁剪。\n检测结果已加入日志，可点「导出」。"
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
        HikLog.i("导出日志: ${HikCameraSource.statsLine()} | ${HikCameraSource.sdkState()}")
        val statusText = buildStatusReport()
        // 拷贝一份软件位图再交给后台线程，当前帧随时会被新帧替换回收
        val frame = cameraView.currentFrame?.takeIf { !it.isRecycled }?.copy(Bitmap.Config.ARGB_8888, false)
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
        appendLine("支持: $supported 模式: ${cameraView.mode.label}")
        appendLine("视图: ${cameraView.width}x${cameraView.height}")
        appendLine("SDK: ${HikCameraSource.sdkState()}")
        appendLine("摄像头状态: ${HikCameraSource.stateName(HikCameraSource.lastCameraState)}")
        appendLine("帧: ${HikCameraSource.statsLine()} UI更新=${cameraView.shownCount} 状态=$lastHealth")
        appendLine("摄像头检测（手动查询快照，非实时状态）：\n$inventoryReport")
        append("帧率: 回调 %.1f / 显示 %.1f fps，已运行 %ds".format(callbackFps, displayFps, (SystemClock.elapsedRealtime() - startedAt) / 1000))
    }

    private fun updateStatus() {
        val now = SystemClock.elapsedRealtime()
        val callbacks = HikCameraSource.callbacks.get()
        val delivered = cameraView.shownCount
        val ready = delivered > modeStartFrames && now - cameraView.lastShownAt < 5_000
        CameraPreviewController.update(this, frameReady = ready)
        sampleHealth(now)
        if (BuildConfig.PRODUCTION) {
            status.text = when {
                !supported -> "当前设备不支持摄像头预览"
                !ready -> "等待摄像头新画面"
                else -> cameraView.mode.label
            }
            checkNoFrame(now, callbacks)
            return
        }
        if (lastStatsAt != 0L && now > lastStatsAt) {
            val seconds = (now - lastStatsAt) / 1000f
            callbackFps = (callbacks - lastStatsCallbacks) / seconds
            displayFps = (delivered - lastStatsDelivered) / seconds
        }
        lastStatsAt = now
        lastStatsCallbacks = callbacks
        lastStatsDelivered = delivered

        val sinceFrame = HikCameraSource.lastFrameAt.let { if (it == 0L) "无" else "${(now - it) / 1000}s 前" }
        status.text = buildString {
            appendLine("${cameraView.mode.label} | 回调 %.1f fps 显示 %.1f fps".format(callbackFps, displayFps))
            CameraCommandProbe.active?.let { appendLine("画面来源 ${CameraPreviewController.commandSource} · ${if (cameraView.inspectingSurface) "底层直显" else "业务裁剪"}")
                if (it.trace == CameraPreviewController.commandSource || it.result.value.contains("失败")) appendLine(it.result.value) }
            appendLine("帧 ${callbacks} UI更新 ${delivered} 失败 ${HikCameraSource.failed.get()} | 最近帧 $sinceFrame")
            appendLine("摄像头状态: ${HikCameraSource.stateName(HikCameraSource.lastCameraState)}")
            append("SDK ${HikCameraSource.sdkState()}")
        }
        status.setTextColor(if (!ready && now - startedAt > 5000) Color.YELLOW else Color.WHITE)
        checkNoFrame(now, callbacks)
    }

    /** 前台按时间采样，即使不再产生回调，也能记录最后一帧的年龄。 */
    private fun sampleHealth(now: Long) {
        if (!supported) return
        val frameAt = HikCameraSource.lastFrameAt
        val shownAt = cameraView.lastShownAt
        val health = when {
            frameAt == 0L -> "等待首个有效回调"
            now - frameAt >= 5_000 -> "有效帧回调已中断"
            shownAt == 0L || now - shownAt >= 5_000 -> "回调有帧，等待UI更新"
            else -> "回调和UI均在更新"
        }
        if (health == lastHealth && now - lastSampleAt < 5_000) return
        lastSampleAt = now
        lastHealth = health
        fun age(time: Long) = if (time == 0L) "无" else "${now - time}ms"
        HikLog.i("[${CameraPreviewController.commandSource}] 业务采样 ${cameraView.mode} $health | ${HikCameraSource.statsLine()} " +
            "UI更新=${cameraView.shownCount} 最近有效回调=${age(frameAt)} 最近UI更新=${age(shownAt)} | ${HikCameraSource.sdkState()}")
    }

    /** 迟迟没有帧时把排查线索打到日志里。 */
    private fun checkNoFrame(now: Long, callbacks: Long) {
        if (!supported || callbacks > 0) return
        val elapsed = now - startedAt
        val threshold = when (noFrameWarned) {
            0 -> 5_000L
            1 -> 15_000L
            2 -> 60_000L
            else -> return
        }
        if (elapsed < threshold) return
        noFrameWarned++
        HikLog.w(
            "${elapsed / 1000}s 内没有收到帧 | ${HikCameraSource.sdkState()} | " +
                "bind=false 说明 HDS 服务没绑上（检查 com.hikauto.device.server 是否运行）；" +
                "bind=true 但 session=false 说明 Surface 还没交给 HDS；都为 true 仍无帧可点“重连”或导出日志"
        )
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
