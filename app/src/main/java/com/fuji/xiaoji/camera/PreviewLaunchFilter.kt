package com.fuji.xiaoji.camera

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.view.Display
import com.fuji.foundation.foreground.ForegroundAppMonitor

/** 配置随 APK 交付，前台状态在收到信号和真正自动置前之前重新获取。 */
internal object PreviewLaunchFilter {
    const val CONFIG_FILE = "preview_ignore_rules.json"
    private const val MAX_SNAPSHOT_AGE_MS = 1_000L
    @Volatile private var loadedRules: List<PreviewIgnoreRule>? = null

    fun decision(
        context: Context, origin: PreviewLaunchOrigin, trace: CameraTrace, stage: String, targetPackage: String? = null,
    ): PreviewIgnoreDecision {
        val rules = if (origin.checkForeground) rules(context) else emptyList()
        if (rules.isEmpty() && targetPackage == null) return PreviewIgnoreDecision.ALLOW
        val displayId = (context as? Activity)?.window?.peekDecorView()?.display?.displayId
            ?: Display.DEFAULT_DISPLAY
        val snapshot = ForegroundAppMonitor.current(context, displayId)
        val age = SystemClock.elapsedRealtime() - snapshot.sampledAtElapsedMs
        val exact = snapshot.hasExactTaskData && snapshot.error == null && snapshot.displayId == displayId &&
            age in 0..MAX_SNAPSHOT_AGE_MS
        val decision = if (targetPackage != null && exact && snapshot.packageName == targetPackage) {
            PreviewIgnoreDecision.TARGET_FOREGROUND
        } else {
            PreviewIgnoreRules.decide(rules, origin, snapshot.packageName, snapshot.activityName, exact)
        }
        val logStage = when (decision) {
            PreviewIgnoreDecision.TARGET_FOREGROUND -> "external_already_foreground"
            PreviewIgnoreDecision.IGNORE -> "preview_ignored"
            PreviewIgnoreDecision.UNKNOWN -> "preview_foreground_unknown"
            PreviewIgnoreDecision.ALLOW -> "preview_allowed"
        }
        val continuing = decision == PreviewIgnoreDecision.ALLOW || decision == PreviewIgnoreDecision.UNKNOWN
        trace.log(logStage, "requestStage=$stage origin=$origin decision=$decision rules=${rules.size} " +
            "package=${snapshot.packageName} activity=${snapshot.activityName} task=${snapshot.taskId} " +
            "display=${snapshot.displayId} requestedDisplay=$displayId exact=$exact ageMs=$age " +
            "source=${snapshot.source} error=${snapshot.error} action=${if (continuing) "continue" else "drop"}")
        return decision
    }

    private fun rules(context: Context): List<PreviewIgnoreRule> = loadedRules ?: synchronized(this) {
        loadedRules ?: runCatching {
            context.assets.open(CONFIG_FILE).bufferedReader(Charsets.UTF_8).use { PreviewIgnoreRules.parse(it.readText()) }
        }.onSuccess { HikLog.i("PreviewIgnoreRules loaded=${it.size} file=$CONFIG_FILE") }
            .onFailure { HikLog.w("PreviewIgnoreRules invalid file=$CONFIG_FILE; keep existing preview behavior", it) }
            .getOrDefault(emptyList()).also { loadedRules = it }
    }
}
