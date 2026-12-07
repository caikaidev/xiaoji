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

    fun allow(context: Context, request: PreviewOpenRequest, trace: CameraTrace, stage: String,
              targetPackage: String? = null): Boolean {
        if (request.ignored) return false
        if (!request.origin.checkForeground) return true
        val rules = rules(context)
        if (rules.isEmpty() && targetPackage == null) return true
        val displayId = (context as? Activity)?.window?.peekDecorView()?.display?.displayId
            ?: Display.DEFAULT_DISPLAY
        val snapshot = ForegroundAppMonitor.current(context, displayId)
        val age = SystemClock.elapsedRealtime() - snapshot.sampledAtElapsedMs
        val exact = snapshot.hasExactTaskData && snapshot.error == null && snapshot.displayId == displayId &&
            age in 0..MAX_SNAPSHOT_AGE_MS
        if (targetPackage != null && exact && snapshot.packageName == targetPackage) {
            trace.log("external_already_foreground", "package=$targetPackage origin=${request.origin}")
            return false
        }
        val decision = PreviewIgnoreRules.decide(rules, request.origin,
            snapshot.packageName, snapshot.activityName, exact)
        if (decision != PreviewIgnoreDecision.ALLOW) {
            trace.log(if (decision == PreviewIgnoreDecision.IGNORE) "preview_ignored" else "preview_foreground_unknown",
                "requestStage=$stage origin=${request.origin} package=${snapshot.packageName} activity=${snapshot.activityName} " +
                    "display=${snapshot.displayId} requestedDisplay=$displayId ageMs=$age source=${snapshot.source} " +
                    "error=${snapshot.error} action=${if (decision == PreviewIgnoreDecision.IGNORE) "drop" else "continue"}")
        }
        return request.allow(decision)
    }

    private fun rules(context: Context): List<PreviewIgnoreRule> = loadedRules ?: synchronized(this) {
        loadedRules ?: runCatching {
            context.assets.open(CONFIG_FILE).bufferedReader(Charsets.UTF_8).use { PreviewIgnoreRules.parse(it.readText()) }
        }.onSuccess { HikLog.i("PreviewIgnoreRules loaded=${it.size} file=$CONFIG_FILE") }
            .onFailure { HikLog.w("PreviewIgnoreRules invalid file=$CONFIG_FILE; keep existing preview behavior", it) }
            .getOrDefault(emptyList()).also { loadedRules = it }
    }
}
