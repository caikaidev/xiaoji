package com.fuji.xiaoji.camera

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.fuji.xiaoji.BuildConfig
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
    private lateinit var observations: LinearLayout
    private var surface: SurfaceView? = null
    private lateinit var mappingLabel: TextView
    private var directRun = 0
    private var exporting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (permissionGateBlocked) return
        if (BuildConfig.PRODUCTION) { finish(); return }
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
        val tools = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "高级工具"
            setOnClickListener {
                if (body.visibility == View.VISIBLE) { stopDirect(); body.visibility = View.GONE }
                else body.visibility = View.VISIBLE
            }
        }
        survey = CameraSourceSurvey(this, probe.evidence, { running ->
            if (running) {
                stopDirect()
                body.visibility = View.GONE
            }
            tools.visibility = if (running) View.GONE else View.VISIBLE
        }, ::export)
        page.addView(survey)
        page.addView(tools, LinearLayout.LayoutParams(-2, -2))
        page.addView(body)
        status = label("等待操作", 14f)
        label("厂家直显 · 移动或遮挡镜头，记录屏幕上的变化", 16f)
        directButton = button(body, "开始厂家直显") {
            if (surface == null) startDirect() else stopDirect()
        }
        preview = FrameLayout(this)
        body.addView(preview, LinearLayout.LayoutParams(-1, dp(220)))
        preview.visibility = android.view.View.GONE
        observations = row()
        listOf("画面在动", "黑屏", "画面定格").forEach { observation ->
            button(observations, observation) {
                val message = "厂家直显 #$directRun · 现场观察 · $observation"
                HikLog.i(message)
                status.text = message
                surface?.let { probe.evidence.captureSurface(it, "direct-$directRun") }
            }
        }
        observations.visibility = android.view.View.GONE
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
        label("实车联调 · 保持预览 30 秒并移动镜头前的物体，点「记录画面」。关闭预览后可导出整轮记录。", 14f)
        val connection = label(ServerWebSocket.statusText(), 14f)
        lifecycleScope.launch { ServerWebSocket.state.collect { connection.text = ServerWebSocket.statusText() } }
        button(body, "通过服务器触发真实 WS 指令") {
            stopDirect()
            startActivity(Intent(this, WsCommandTestActivity::class.java))
        }
        button(body, "导出本轮诊断") { export() }
        lifecycleScope.launch { probe.result.collect { status.text = it } }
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
        val view = SurfaceView(this)
        surface = view
        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                HikLog.i("厂家直显 #$run surfaceCreated")
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (surface !== view || !holder.surface.isValid || width <= 0 || height <= 0) return
                HikLog.i("厂家直显 #$run surfaceChanged ${width}x$height format=$format")
                val submitted = HikCameraSource.attachSurface(holder.surface, width, height)
                status.text = if (submitted) "Surface 已提交，请记录实际画面" else "提交 Surface 失败，请导出诊断"
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                HikLog.i("厂家直显 #$run surfaceDestroyed")
                HikCameraSource.detachSurface(holder.surface)
            }
        })
        preview.visibility = android.view.View.VISIBLE
        observations.visibility = android.view.View.VISIBLE
        preview.addView(view, FrameLayout.LayoutParams(-1, -1))
        directButton.text = "结束厂家直显"
    }

    private fun stopDirect() {
        val view = surface ?: return
        surface = null
        preview.removeView(view)
        preview.visibility = android.view.View.GONE
        observations.visibility = android.view.View.GONE
        directButton.text = "开始厂家直显"
    }

    override fun onPause() {
        if (::survey.isInitialized) survey.pause()
        stopDirect()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (::survey.isInitialized) survey.resume()
    }

    override fun onDestroy() {
        if (::probe.isInitialized && CameraCommandProbe.active === probe) {
            CameraCommandProbe.active = null
            probe.evidence.clean()
        }
        super.onDestroy()
    }

    private fun export() {
        if (exporting) return
        exporting = true
        val report = "摄像头现场测试 v${BuildConfig.VERSION_NAME} · ${probe.trace}\n${probe.result.value}\n" +
            "逐路测试（SDK 独立选择，现场观察）\n${survey.report()}\n${CameraPositionMapping.summary(this)}\n${ServerWebSocket.statusText()}\n${HikCameraSource.environment(this)}"
        lifecycleScope.launch {
            try {
                val archive = probe.evidence.archive(report)
                HikLogExporter.share(this@CameraTestActivity, listOf(archive))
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
