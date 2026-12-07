package com.fuji.xiaoji.camera

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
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
import com.fuji.xiaoji.permission.PermissionGuardActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 现场测试仅转发外部预览请求，并保留既有日志及历史截图的导出入口。 */
class CameraTestActivity : PermissionGuardActivity() {
    private lateinit var probe: CameraCommandProbe
    private lateinit var body: LinearLayout
    private lateinit var status: TextView
    private var exporting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (permissionGateBlocked) return
        if (!DebugSettingsAccess.allowPage(this)) return
        probe = CameraCommandProbe(applicationContext, lifecycleScope)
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
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        button(page, "打开海康预览") {
            try {
                HikPreviewApp.open(this, PreviewLaunchOrigin.MANUAL, "摄像头现场测试")
            } catch (e: RuntimeException) {
                Toast.makeText(this, com.fuji.xiaoji.R.string.settings_camera_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
        button(page, "模拟收到 BSD 告警") { HikVehicleMonitor.simulateBsdAlarm(application) }
        button(page, "导出诊断日志和历史快照") { export() }
        page.addView(body)
        status = label("等待操作", 14f)
        CameraCommandProbe.actions.chunked(2).forEach { group ->
            val line = row()
            group.forEach { action -> button(line, action.label) {
                probe.submit(action)
            } }
        }
        val connection = label(ServerWebSocket.statusText(), 14f)
        lifecycleScope.launch { ServerWebSocket.state.collect { connection.text = ServerWebSocket.statusText() } }
        button(body, "通过服务器触发真实 WS 指令") {
            startActivity(Intent(this, WsCommandTestActivity::class.java))
        }
        lifecycleScope.launch { probe.result.collect { status.text = it } }
    }

    override fun onDestroy() {
        HikVehicleMonitor.stopStandaloneTest()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        DebugSettingsAccess.allowPage(this)
    }

    private fun export() {
        if (exporting) return
        exporting = true
        val report = "摄像头现场测试 v${BuildConfig.VERSION_NAME} · ${probe.trace}\n${probe.result.value}\n" +
            "外部预览 ${HikPreviewApp.PACKAGE}\n${ServerWebSocket.statusText()}"
        lifecycleScope.launch {
            try {
                val archive = probe.evidence.archive(report)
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
