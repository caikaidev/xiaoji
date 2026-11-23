package com.fuji.xiaoji.camera

import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.hikauto.sdk.hds.HikCameraConstant
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 直接选择四个 SDK 视频源，自动保存完整回调帧及独立的 Surface 采样。 */
internal class CameraSourceSurvey(
    private val host: CameraTestActivity,
    private val evidence: CameraTestEvidence,
    private val onRunning: (Boolean) -> Unit,
    private val share: () -> Unit,
) : LinearLayout(host) {
    private val sources = listOf(HikCameraConstant.Camera01, HikCameraConstant.Camera02,
        HikCameraConstant.Camera03, HikCameraConstant.Camera04)
    private val results = linkedMapOf<String, String>()
    private val heading = TextView(host).apply { textSize = 22f }
    private val hint = TextView(host).apply { textSize = 16f }
    private val preview = FrameLayout(host)
    private val primary = MaterialButton(host)
    private val secondary = Button(host, null, android.R.attr.borderlessButtonStyle)
    private var index = -1
    private var attempt = 0
    private var live: HikCameraView? = null
    private var scan: Job? = null
    private var started = 0L

    init {
        orientation = VERTICAL
        addView(heading)
        addView(hint, LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(12) })
        addView(preview, LayoutParams(-1, dp(216)))
        addView(primary, LayoutParams(-1, -2))
        addView(secondary, LayoutParams(-2, -2))
        preview.visibility = View.GONE
        heading.text = "摄像头画面测试"
        hint.text = "自动测试四路画面，每路约 15 秒。"
        primary.text = "开始测试"
        primary.setOnClickListener {
            when (index) {
                -1 -> begin()
                sources.size -> share()
                else -> { pause(); finishSurvey("已提前结束") }
            }
        }
        secondary.text = "分享已保存的结果"
        secondary.setOnClickListener { if (index == sources.size) begin() else share() }
        secondary.visibility = if (evidence.hasHistory()) View.VISIBLE else View.GONE
    }

    private fun begin() {
        if (CameraPreviewController.state.value.phase !in setOf("closed", "error")) {
            hint.text = "请先关闭正在运行的业务预览。"
            return
        }
        results.clear()
        evidence.beginRun()
        if (Build.VERSION.SDK_INT < HikCameraSource.MIN_SDK || !HikCameraSource.isHdsInstalled(host)) {
            finishSurvey("当前设备无法使用海康 HDS")
            return
        }
        index = 0
        attempt = 0
        onRunning(true)
        preview.visibility = View.VISIBLE
        secondary.visibility = View.GONE
        primary.text = "提前结束"
        resume()
    }

    fun resume() {
        if (index !in sources.indices || scan?.isActive == true ||
            CameraPreviewController.state.value.phase !in setOf("closed", "error")) return
        scan = host.lifecycleScope.launch {
            while (index in sources.indices) {
                val id = sources[index]
                val tag = "$id-visit${++attempt}"
                val view = HikCameraView(host)
                live = view
                started = SystemClock.elapsedRealtime()
                heading.text = "第 ${index + 1} / 4 路 · $id"
                hint.text = "正在采集完整画面…"
                evidence.record("$tag 开始 selectCamera")
                view.firstFrame = { bitmap ->
                    evidence.record("$tag 首帧 ${bitmap.width}×${bitmap.height} 耗时=${SystemClock.elapsedRealtime() - started}ms")
                    evidence.captureFrame(bitmap, CameraMode.OVERVIEW, "$tag-first-callback")
                }
                HikCameraSource.sink = view
                val submitted = HikCameraSource.start(host, id)
                if (submitted) {
                    preview.addView(view, FrameLayout.LayoutParams(-1, -1))
                    for (seconds in listOf(2, 7, 15)) {
                        delay((started + seconds * 1_000L - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                        sample(tag, view, "t${seconds}s")
                    }
                    evidence.awaitCaptures()
                }
                val elapsed = SystemClock.elapsedRealtime() - started
                val summary = if (submitted) "回调 ${HikCameraSource.callbacks.get()} · 显示 ${view.shownCount}"
                    else "打开请求失败"
                results[id] = summary
                evidence.record("$tag $summary 耗时=${elapsed}ms")
                releaseSource()
                index++
            }
            finishSurvey("测试完成")
        }
    }

    private fun sample(tag: String, view: HikCameraView, marker: String) {
        val now = SystemClock.elapsedRealtime()
        val age = view.lastShownAt.takeIf { it > 0 }?.let { "${now - it}ms" } ?: "无"
        evidence.record("$tag $marker 已观察=${now - started}ms 状态=${HikCameraSource.stateName(HikCameraSource.lastCameraState)} " +
            "${HikCameraSource.statsLine()} UI更新=${view.shownCount} 最近UI=$age | ${HikCameraSource.sdkState()}")
        view.captureSource(evidence, "$tag-$marker")
    }

    private fun finishSurvey(message: String) {
        index = sources.size
        evidence.record(message)
        preview.visibility = View.GONE
        heading.text = message
        hint.text = report().ifBlank { "可以分享本次诊断记录。" }
        primary.text = "分享结果"
        secondary.text = "重新测试"
        secondary.visibility = View.VISIBLE
        onRunning(false)
    }

    fun report() = results.map { (id, outcome) -> "$id  ·  $outcome" }.joinToString("\n")

    fun pause() {
        scan?.cancel()
        scan = null
        live?.let { view ->
            val id = sources[index]
            sample("$id-visit$attempt", view, "interrupted")
            results[id] = "已中断 · 回调 ${HikCameraSource.callbacks.get()} · 显示 ${view.shownCount}"
        }
        releaseSource()
    }

    private fun releaseSource() {
        val view = live ?: return
        live = null
        view.firstFrame = null
        if (HikCameraSource.sink === view) {
            HikCameraSource.sink = null
            preview.removeView(view)
            HikCameraSource.stop()
        } else preview.removeView(view)
        view.release()
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
}
