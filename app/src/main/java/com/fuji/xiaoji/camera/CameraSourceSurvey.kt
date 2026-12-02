package com.fuji.xiaoji.camera

import android.os.Build
import android.os.SystemClock
import android.view.Gravity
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
    private enum class Stage(val label: String, val key: String, val cameraId: String?) {
        PDF("厂家直显", "pdf-direct", null),
        UNI("uni-app 总览", "uni-Camera01", HikCameraConstant.Camera01),
        CAM1("Camera01", "Camera01", HikCameraConstant.Camera01),
        CAM2("Camera02", "Camera02", HikCameraConstant.Camera02),
        CAM3("Camera03", "Camera03", HikCameraConstant.Camera03),
        CAM4("Camera04", "Camera04", HikCameraConstant.Camera04),
    }
    private val stages = Stage.entries
    private var direct: DirectCameraSurface? = null
    private val results = linkedMapOf<String, String>()
    private val heading = TextView(host).apply { textSize = 22f }
    private val hint = TextView(host).apply { textSize = 16f }
    private val preview = CameraTestViewport(host)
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
        addView(preview, LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        addView(primary, LayoutParams(-1, -2))
        addView(secondary, LayoutParams(-2, -2))
        preview.visibility = View.GONE
        heading.text = "摄像头画面测试"
        hint.text = "先对照厂家直显和 uni-app 总览，再测试四路，约 90 秒。"
        primary.text = "开始测试"
        primary.setOnClickListener {
            when (index) {
                -1 -> begin()
                stages.size -> share()
                else -> { pause(); finishSurvey("已提前结束") }
            }
        }
        secondary.text = "分享已保存的结果和业务快照"
        secondary.setOnClickListener { if (index == stages.size) begin() else share() }
        secondary.visibility = if (evidence.hasHistory()) View.VISIBLE else View.GONE
    }

    private fun begin() {
        if (CameraPreviewController.state.value.phase !in setOf("closed", "error")) {
            hint.text = "请先关闭正在运行的业务预览。"
            return
        }
        results.clear()
        evidence.beginRun()
        if (Build.VERSION.SDK_INT < HikCameraSource.MIN_SDK || !HikCameraSource.isHdsInstalled(host) ||
            !HikCameraSource.initialize(host)) {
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
        if (index !in stages.indices || scan?.isActive == true ||
            CameraPreviewController.state.value.phase !in setOf("closed", "error")) return
        scan = host.lifecycleScope.launch {
            while (index in stages.indices) {
                val stage = stages[index]
                val tag = "${stage.key}-visit${++attempt}"
                started = SystemClock.elapsedRealtime()
                heading.text = "${index + 1} / ${stages.size} · ${stage.label}"
                hint.text = "正在采集完整画面…"
                val opened = openStage(stage, tag)
                if (opened) {
                    for (seconds in listOf(2, 7, 15)) {
                        delay((started + seconds * 1_000L - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                        sample(tag, "t${seconds}s")
                    }
                    evidence.awaitCaptures()
                }
                val summary = when {
                    !opened -> "打开请求失败"
                    stage == Stage.PDF -> if (direct?.submitted == true) "Surface 已提交" else "Surface 未提交"
                    else -> "回调 ${HikCameraSource.callbacks.get()} · 显示 ${live?.shownCount ?: 0}"
                }
                results[stage.label] = summary
                evidence.record("$tag $summary 耗时=${SystemClock.elapsedRealtime() - started}ms")
                releaseSource()
                index++
            }
            finishSurvey("测试完成")
        }
    }

    private fun openStage(stage: Stage, tag: String): Boolean {
        val id = stage.cameraId
        if (id == null) {
            evidence.record("$tag PDF 直显，不选通道，不注册帧回调")
            val view = DirectCameraSurface(host, tag) { evidence.record("$tag Surface 提交=$it") }
            direct = view
            preview.addView(view, FrameLayout.LayoutParams(-1, -1))
            return true
        }
        evidence.record("$tag 开始 selectCamera($id)")
        val view = HikCameraView(host).apply { useUniAppTiming = stage == Stage.UNI }
        live = view
        view.firstFrame = { bitmap ->
            evidence.record("$tag 首帧 ${bitmap.width}×${bitmap.height} 耗时=${SystemClock.elapsedRealtime() - started}ms")
            evidence.captureFrame(bitmap, CameraMode.OVERVIEW, "$tag-first-callback")
        }
        HikCameraSource.sink = view
        if (!HikCameraSource.start(host, id)) return false
        preview.addView(view, FrameLayout.LayoutParams(-1, -1))
        return true
    }

    private fun sample(tag: String, marker: String) {
        direct?.let { view ->
            evidence.record("$tag $marker 直显提交=${view.submitted} 输出=${view.holder.surfaceFrame} | ${HikCameraSource.sdkState()}")
            evidence.captureSurface(view, "$tag-$marker-surface")
            return
        }
        val view = live ?: return
        val now = SystemClock.elapsedRealtime()
        val age = view.lastShownAt.takeIf { it > 0 }?.let { "${now - it}ms" } ?: "无"
        evidence.record("$tag $marker 已观察=${now - started}ms 状态=${HikCameraSource.stateName(HikCameraSource.lastCameraState)} " +
            "${HikCameraSource.statsLine()} UI更新=${view.shownCount} 最近UI=$age | ${HikCameraSource.sdkState()}")
        view.captureSource(evidence, "$tag-$marker")
    }

    private fun finishSurvey(message: String) {
        index = stages.size
        evidence.record(message)
        preview.visibility = View.GONE
        heading.text = message
        hint.text = report().ifBlank { "可以分享本次诊断记录。" }
        primary.text = "导出测试结果和业务快照"
        secondary.text = "重新测试"
        secondary.visibility = View.VISIBLE
        onRunning(false)
    }

    fun report() = results.map { (id, outcome) -> "$id  ·  $outcome" }.joinToString("\n")

    fun pause() {
        scan?.cancel()
        scan = null
        if (index in stages.indices && (direct != null || live != null)) {
            val stage = stages[index]
            sample("${stage.key}-visit$attempt", "interrupted")
            results[stage.label] = "已中断"
        }
        releaseSource()
    }

    private fun releaseSource() {
        direct?.let { preview.removeView(it) }
        direct = null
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
