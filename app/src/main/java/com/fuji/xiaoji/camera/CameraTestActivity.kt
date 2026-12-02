package com.fuji.xiaoji.camera

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.settings.DebugSettingsAccess
import com.fuji.xiaoji.diagnostics.WsCommandTestActivity
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.fuji.xiaoji.permission.PermissionGuardActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 现场测试入口。直显和业务预览分别持有 Surface，切换前先释放直显。 */
class CameraTestActivity : PermissionGuardActivity() {
    private lateinit var probe: CameraCommandProbe
    private lateinit var survey: CameraSourceSurvey
    private lateinit var body: LinearLayout
    private lateinit var preview: FrameLayout
    private lateinit var status: TextView
    private lateinit var directButton: Button
    private var surface: SurfaceView? = null
    private lateinit var mappingLabel: TextView
    private var directRun = 0
    private var exporting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (permissionGateBlocked) return
        if (!DebugSettingsAccess.allowPage(this)) return
        probe = CameraCommandProbe(applicationContext, lifecycleScope)
        CameraCommandProbe.active = probe
        title = "摄像头现场测试"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        val scroll = ScrollView(this).apply { addView(page) }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)
        ViewCompat.requestApplyInsets(scroll)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val diagnostic = button(page, "业务预览诊断") { choosePreviewDiagnostic() }
        val framing = button(page, "转向和倒车取景") { configureGearFraming() }
        val simulateAlarm = button(page, "模拟收到 BSD 告警") {
            if (probe.busy) {
                Toast.makeText(this, "请等待当前测试完成", Toast.LENGTH_SHORT).show()
                return@button
            }
            survey.pause()
            stopDirect()
            HikVehicleMonitor.simulateBsdAlarm(application)
        }
        val exportPreview = button(page, "导出日志和业务预览快照") { export(businessOnly = true) }
        val tools = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "高级工具"
            setOnClickListener {
                if (body.visibility == View.VISIBLE) { stopDirect(); body.visibility = View.GONE }
                else body.visibility = View.VISIBLE
            }
        }
        survey = CameraSourceSurvey(this, probe.evidence, { running ->
            diagnostic.isEnabled = !running
            framing.isEnabled = !running
            simulateAlarm.isEnabled = !running
            exportPreview.isEnabled = !running
            if (running) {
                stopDirect()
                body.visibility = View.GONE
            }
            tools.visibility = if (running) View.GONE else View.VISIBLE
        }, { export() })
        page.addView(survey)
        page.addView(tools, LinearLayout.LayoutParams(-2, -2))
        page.addView(body)
        status = label("等待操作", 14f)
        label("厂家直显对照", 16f)
        directButton = button(body, "开始厂家直显") {
            if (surface == null) startDirect() else {
                val current = surface ?: return@button
                directButton.isEnabled = false
                probe.evidence.captureSurface(current, "direct-$directRun")
                lifecycleScope.launch {
                    probe.evidence.awaitCaptures()
                    if (current === surface) stopDirect()
                    directButton.isEnabled = true
                }
            }
        }
        preview = CameraTestViewport(this)
        body.addView(preview, LinearLayout.LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        preview.visibility = android.view.View.GONE
        label("模拟摄像头指令", 18f)
        mappingLabel = label(CameraPositionMapping.summary(this), 14f)
        button(body, "设置左侧、右侧、车后对应的视频") { configurePosition() }
        HikLog.i("进入摄像头现场测试 | ${probe.trace} | ${mappingLabel.text}")
        CameraCommandProbe.actions.chunked(2).forEach { group ->
            val line = row()
            group.forEach { action -> button(line, action.label) {
                stopDirect()
                probe.submit(action)
            } }
        }
        label("实车联调 · 可在预览中保存当前画面。", 14f)
        val connection = label(ServerWebSocket.statusText(), 14f)
        lifecycleScope.launch { ServerWebSocket.state.collect { connection.text = ServerWebSocket.statusText() } }
        button(body, "通过服务器触发真实 WS 指令") {
            stopDirect()
            startActivity(Intent(this, WsCommandTestActivity::class.java))
        }
        button(body, "导出现场诊断（含已采集的业务快照）") { export() }
        lifecycleScope.launch { probe.result.collect { status.text = it } }
    }

    private fun choosePreviewDiagnostic() {
        var mode = CameraPreviewDiagnosticTrial.Mode.FIXED
        MaterialAlertDialogBuilder(this)
            .setTitle("选择本次业务预览的取流方式")
            .setSingleChoiceItems(arrayOf("业务预览（固定取流尺寸，优先 1280×720）", "旧版对照（车机协商尺寸）"), 0) { _, index ->
                mode = if (index == 0) CameraPreviewDiagnosticTrial.Mode.FIXED else CameraPreviewDiagnosticTrial.Mode.LIVE
            }
            .setPositiveButton("立即打开业务预览") { _, _ -> startPreviewDiagnostic(mode, waitForSignal = false) }
            .setNeutralButton("等待真实转向/报警") { _, _ -> chooseDiagnosticSignal(mode) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseDiagnosticSignal(mode: CameraPreviewDiagnosticTrial.Mode) {
        val options = listOf(null to "任一真实信号") + CameraPositionMapping.gearLabels.toList() + ("bsd" to "BSD 告警")
        MaterialAlertDialogBuilder(this).setTitle("要采集哪种真实信号？")
            .setItems(options.map { it.second }.toTypedArray()) { _, index ->
                startPreviewDiagnostic(mode, waitForSignal = true, target = options[index].first)
            }.show()
    }

    private fun startPreviewDiagnostic(mode: CameraPreviewDiagnosticTrial.Mode, waitForSignal: Boolean, target: String? = null) {
        if (probe.busy || CameraPreviewController.state.value.phase !in setOf("closed", "error")) {
            Toast.makeText(this, "请先关闭当前业务预览后再开始诊断", Toast.LENGTH_SHORT).show()
            return
        }
        survey.pause()
        stopDirect()
        if (waitForSignal) {
            CameraPreviewDiagnosticTrial.arm(mode, target = target)
            HikLog.i("CameraEvidence trial=armed mode=$mode target=${target ?: "any"} timeoutMs=120000")
            val name = CameraPositionMapping.gearLabels[target] ?: if (target == "bsd") "BSD 告警" else "转向、倒车或报警"
            Toast.makeText(this, "请在 2 分钟内触发$name", Toast.LENGTH_LONG).show()
            finish()
        } else {
            try {
                CameraPreviewController.openDiagnosticPreview(this, mode)
            } catch (e: Exception) {
                HikLog.w("现场诊断打开业务预览失败", e)
                Toast.makeText(this, "业务预览打开失败，请查看日志", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun configurePosition() {
        val positions = CameraPositionMapping.positions.entries.toList()
        MaterialAlertDialogBuilder(this).setTitle("选择要标定的方位")
            .setItems(positions.map { it.value }.toTypedArray()) { _, index ->
                val position = positions[index]
                val modes = CameraMode.entries.filter { it != CameraMode.OVERVIEW }
                val options = CameraCommandProbe.actions.filter { it.camera?.startsWith("ch") == true }
                    .map { it.label } + "使用构建默认值"
                MaterialAlertDialogBuilder(this).setTitle("${position.value}镜头位于哪个象限？")
                    .setItems(options.toTypedArray()) { _, choice ->
                        CameraPositionMapping.save(this, position.key, modes.getOrNull(choice))
                        mappingLabel.text = CameraPositionMapping.summary(this)
                    }.show()
            }.show()
    }

    private fun configureGearFraming() {
        val gears = CameraPositionMapping.gearLabels.entries.toList()
        val initial = BooleanArray(gears.size) { CameraPositionMapping.usesWholeGearFrame(this, gears[it].key) }
        val checked = initial.copyOf()
        MaterialAlertDialogBuilder(this)
            .setTitle("车机已切到单路时，勾选该方向显示整帧")
            .setMultiChoiceItems(gears.map { it.value }.toTypedArray(), checked) { _, index, enabled ->
                checked[index] = enabled
            }
            .setPositiveButton("保存") { _, _ ->
                gears.forEachIndexed { index, gear ->
                    if (checked[index] != initial[index]) CameraPositionMapping.saveWholeGearFrame(this, gear.key, checked[index])
                }
                mappingLabel.text = CameraPositionMapping.summary(this)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startDirect() {
        if (probe.busy || CameraPreviewController.state.value.phase !in setOf("closed", "error")) {
            status.text = "请先关闭业务预览"
            return
        }
        if (Build.VERSION.SDK_INT < HikCameraSource.MIN_SDK || !HikCameraSource.isHdsInstalled(this) ||
            !HikCameraSource.initialize(this)) {
            status.text = "当前设备无法初始化海康 HDS"
            HikLog.w("厂家直显：${status.text}")
            return
        }
        val run = ++directRun
        val view = DirectCameraSurface(this, "厂家直显 #$run") { submitted ->
            status.text = if (submitted) "直显输出 1280×720 · 结束时保存完整截图" else "提交 Surface 失败，请导出诊断"
        }
        surface = view
        preview.visibility = android.view.View.VISIBLE
        preview.addView(view, FrameLayout.LayoutParams(-1, -1))
        directButton.text = "结束厂家直显"
    }

    private fun stopDirect() {
        val view = surface ?: return
        surface = null
        preview.removeView(view)
        preview.visibility = android.view.View.GONE
        directButton.text = "开始厂家直显"
    }

    override fun onPause() {
        if (::survey.isInitialized) survey.pause()
        stopDirect()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (!DebugSettingsAccess.allowPage(this)) return
        if (::survey.isInitialized) survey.resume()
    }

    override fun onDestroy() {
        if (::probe.isInitialized && CameraCommandProbe.active === probe) {
            CameraCommandProbe.active = null
        }
        super.onDestroy()
    }

    private fun export(businessOnly: Boolean = false) {
        if (exporting) return
        exporting = true
        val report = "摄像头现场测试 v${BuildConfig.VERSION_NAME} · ${probe.trace}\n${probe.result.value}\n" +
            "逐路测试（SDK 全帧，自动采样）\n${survey.report()}\n${CameraPositionMapping.summary(this)}\n${ServerWebSocket.statusText()}\n${HikCameraSource.environment(this)}"
        lifecycleScope.launch {
            try {
                val archive = probe.evidence.archive(report, businessOnly)
                val message = if (archive.previewPairs == 0) "日志已导出，本机暂无成对的业务原帧和屏幕图"
                    else "日志已导出，含 ${archive.previewPairs} 组业务原帧和屏幕图"
                Toast.makeText(this@CameraTestActivity, message, Toast.LENGTH_LONG).show()
                HikLogExporter.share(this@CameraTestActivity, listOf(archive.file))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                HikLog.e("导出现场诊断失败", error)
                android.widget.Toast.makeText(this@CameraTestActivity, "导出失败，请重试", android.widget.Toast.LENGTH_LONG).show()
            } finally {
                exporting = false
            }
        }
    }

    private fun row() = LinearLayout(this).also { body.addView(it) }

    private fun label(value: String, size: Float) = TextView(this).apply {
        text = value
        textSize = size
        setPadding(0, dp(8), 0, dp(4))
        body.addView(this)
    }

    private fun button(parent: LinearLayout, name: String, click: () -> Unit) = Button(this).apply {
        text = name
        setOnClickListener { click() }
        val params = if (parent.orientation == LinearLayout.HORIZONTAL) LinearLayout.LayoutParams(0, -2, 1f)
            else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, -2)
        parent.addView(this, params)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
