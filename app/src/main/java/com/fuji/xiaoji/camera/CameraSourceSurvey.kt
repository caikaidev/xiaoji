package com.fuji.xiaoji.camera

import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hikauto.sdk.hds.HikCameraConstant
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 直接选择 AAR 声明的视频源，每一路使用新的 Surface 和视图，观察结果仅作本轮记录。 */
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
    private val retry = android.widget.Button(host, null, android.R.attr.borderlessButtonStyle)
    private var index = -1
    private var view: HikCameraView? = null
    private var sample: Job? = null
    private var advance: Job? = null
    private var started = 0L
    private var note = ""

    init {
        orientation = VERTICAL
        addView(heading)
        addView(hint, LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(12) })
        addView(preview, LayoutParams(-1, dp(216)))
        addView(primary, LayoutParams(-1, -2))
        addView(retry, LayoutParams(-2, -2))
        retry.text = "重新测试"
        retry.visibility = View.GONE
        retry.setOnClickListener { begin() }
        preview.visibility = View.GONE
        heading.text = "摄像头画面测试"
        hint.text = "依次看 4 个视频源，记录每路拍到哪里。"
        primary.text = "开始逐路测试"
        primary.setOnClickListener {
            when (index) {
                -1 -> begin()
                sources.size -> share()
                else -> observe()
            }
        }
    }

    private fun begin() {
        if (CameraPreviewController.state.value.phase !in setOf("closed", "error")) {
            hint.text = "请先关闭正在运行的业务预览。"
            return
        }
        results.clear()
        note = ""
        retry.visibility = View.GONE
        if (Build.VERSION.SDK_INT < HikCameraSource.MIN_SDK || !HikCameraSource.isHdsInstalled(host)) {
            note = "当前设备未满足海康 HDS 预览条件"
            HikLog.w(note)
            finishSurvey()
            return
        }
        index = 0
        onRunning(true)
        openSource()
    }

    private fun openSource() {
        if (index !in sources.indices || view != null) return
        val id = sources[index]
        val live = HikCameraView(host)
        view = live
        started = SystemClock.elapsedRealtime()
        heading.text = "第 ${index + 1} / ${sources.size} 路 · $id"
        hint.text = "移动或遮挡镜头，看这一路拍到哪里。"
        preview.visibility = View.VISIBLE
        HikLog.i("逐路测试 $id 开始 | selectCamera 全帧，不裁剪")
        HikCameraSource.sink = live
        val submitted = HikCameraSource.start(host, id)
        if (submitted) preview.addView(live, FrameLayout.LayoutParams(-1, -1))
        else hint.text = "视频源打开请求失败，可以记录「没有画面」并继续。"
        primary.text = "记录这路画面"
        primary.isEnabled = !submitted
        sample = host.lifecycleScope.launch {
            // 给硬件留出切换时间，避免现场连续点击误记上一幅画面。
            delay(2_000)
            primary.isEnabled = true
            while (view === live) {
                logSample(id, live)
                delay(5_000)
            }
        }
    }

    private fun logSample(id: String, live: HikCameraView) {
        val age = live.lastShownAt.takeIf { it > 0 }?.let { "${SystemClock.elapsedRealtime() - it}ms" } ?: "无"
        HikLog.i("逐路测试 $id 已观察=${SystemClock.elapsedRealtime() - started}ms " +
            "状态=${HikCameraSource.stateName(HikCameraSource.lastCameraState)} ${HikCameraSource.statsLine()} " +
            "UI更新=${live.shownCount} 最近UI=$age | ${HikCameraSource.sdkState()}")
    }

    private fun observe() {
        val live = view ?: return
        val id = sources[index]
        val choices = mutableListOf("左侧", "右侧", "车后", "车前", "多路拼接画面")
        if (index > 0) choices.add("与上一路画面相同")
        choices.addAll(listOf("没有画面", "画面定格", "其他 / 无法确认"))
        MaterialAlertDialogBuilder(host).setTitle("$id 拍到了什么？")
            .setItems(choices.toTypedArray()) { _, which ->
                if (view !== live) return@setItems
                val observation = choices[which]
                logSample(id, live)
                results[id] = observation
                HikLog.i("逐路测试 $id 现场选择=$observation")
                live.captureSource(evidence, id)
                primary.isEnabled = false
                advance = host.lifecycleScope.launch {
                    withTimeoutOrNull(2_000) { evidence.awaitCaptures() }
                    if (view !== live) return@launch
                    releaseSource()
                    index++
                    if (index == sources.size) finishSurvey() else openSource()
                }
            }.setNegativeButton("再看一下", null).show()
    }

    private fun finishSurvey() {
        index = sources.size
        preview.visibility = View.GONE
        heading.text = if (results.isEmpty()) "设备无法预览" else "已测完 ${results.size} 路"
        hint.text = report()
        primary.text = "分享测试结果"
        primary.isEnabled = true
        retry.visibility = View.VISIBLE
        onRunning(false)
    }

    fun report() = (listOf(note).filter { it.isNotEmpty() } +
        results.map { (id, outcome) -> "$id  ·  $outcome" }).joinToString("\n")

    fun pause() {
        advance?.cancel()
        releaseSource()
    }

    fun resume() {
        if (index in sources.indices && CameraPreviewController.state.value.phase in setOf("closed", "error")) openSource()
    }

    private fun releaseSource() {
        sample?.cancel()
        val live = view ?: return
        view = null
        if (HikCameraSource.sink === live) {
            HikCameraSource.sink = null
            preview.removeView(live)
            HikCameraSource.stop()
        } else preview.removeView(live)
        live.release()
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
}
