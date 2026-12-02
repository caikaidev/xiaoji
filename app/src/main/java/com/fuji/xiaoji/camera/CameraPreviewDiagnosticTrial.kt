package com.fuji.xiaoji.camera

import android.os.SystemClock

/** 只在现场测试页显式启用。所有入口都由主线程调用，进程退出时自动失效。 */
internal object CameraPreviewDiagnosticTrial {
    /** FIXED 使用业务预览的尺寸策略，LIVE 用旧版系统协商方式作对照。 */
    enum class Mode { LIVE, FIXED }

    private data class Trial(val mode: Mode, val pageToken: Long?, val expiresAt: Long, val target: String? = null)
    private var trial: Trial? = null

    fun arm(mode: Mode, now: Long = SystemClock.elapsedRealtime(), target: String? = null) {
        trial = Trial(mode, null, now + 120_000L, target)
    }

    /** 已有页面只有取流策略相同时才接入采样，避免为了诊断重开相机。 */
    fun bind(
        pageToken: Long,
        now: Long = SystemClock.elapsedRealtime(),
        signal: String? = null,
        currentMode: Mode? = null,
    ): Mode? {
        val waiting = active(now) ?: return null
        if (waiting.pageToken != null) return null
        if (waiting.target != null && waiting.target != signal) return null
        if (currentMode != null && currentMode != waiting.mode) return null
        trial = waiting.copy(pageToken = pageToken, expiresAt = now + 20_000L)
        return waiting.mode
    }

    fun finishIfOtherSignal(pageToken: Long, signal: String?) {
        val current = trial ?: return
        if (current.pageToken == pageToken && current.target != null && current.target != signal) finish(pageToken)
    }

    fun bindImmediate(pageToken: Long, mode: Mode, now: Long = SystemClock.elapsedRealtime()) {
        trial = Trial(mode, pageToken, now + 20_000L)
    }

    fun modeFor(pageToken: Long, now: Long = SystemClock.elapsedRealtime()): Mode? =
        active(now)?.takeIf { it.pageToken == pageToken }?.mode

    fun finish(pageToken: Long) {
        if (trial?.pageToken == pageToken) trial = null
    }

    private fun active(now: Long): Trial? {
        val current = trial ?: return null
        if (now < current.expiresAt) return current
        trial = null
        return null
    }
}
