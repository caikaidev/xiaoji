package com.fuji.xiaoji.camera

import org.json.JSONArray
import org.json.JSONTokener

/** 只有指定应用的指定 Activity 才能匹配；不支持整应用、前缀或通配规则。 */
internal data class PreviewIgnoreRule(val packageName: String, val activity: String)

internal enum class PreviewLaunchOrigin(val checkForeground: Boolean) {
    MANUAL(false), TURN(true), REVERSE(false), MESSAGE(true), BSD(true),
}

internal enum class PreviewIgnoreDecision { ALLOW, IGNORE, UNKNOWN, TARGET_FOREGROUND }

internal object PreviewIgnoreRules {
    private val packagePattern = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")
    private val activityPattern = Regex("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+")

    /** 文件出错时整体拒绝配置，由调用方记录错误并保留原预览行为。 */
    fun parse(text: String): List<PreviewIgnoreRule> {
        val tokener = JSONTokener(text)
        val entries = tokener.nextValue() as? JSONArray
            ?: throw IllegalArgumentException("预览忽略配置必须是 JSON 数组")
        require(tokener.nextClean() == '\u0000') { "配置数组后不能附加其他内容" }
        return (0 until entries.length()).map { index ->
            val entry = entries.optJSONObject(index)
                ?: throw IllegalArgumentException("第 ${index + 1} 条规则必须是对象")
            require(entry.keys().asSequence().toSet() == setOf("packageName", "activity")) {
                "第 ${index + 1} 条规则仅允许 packageName 和 activity 两个字段"
            }
            val packageName = entry.opt("packageName") as? String
            val activity = entry.opt("activity") as? String
            require(packageName != null && packagePattern.matches(packageName)) {
                "第 ${index + 1} 条规则的 packageName 无效"
            }
            require(activity != null && activityPattern.matches(activity)) {
                "第 ${index + 1} 条规则的 activity 必须是完整类名"
            }
            PreviewIgnoreRule(packageName, activity)
        }.distinct()
    }

    fun decide(
        rules: List<PreviewIgnoreRule>,
        origin: PreviewLaunchOrigin,
        packageName: String?,
        activityName: String?,
        exact: Boolean,
    ): PreviewIgnoreDecision {
        if (!origin.checkForeground || rules.isEmpty()) return PreviewIgnoreDecision.ALLOW
        if (!exact || packageName.isNullOrBlank() || activityName.isNullOrBlank()) {
            return PreviewIgnoreDecision.UNKNOWN
        }
        return if (rules.any { it.packageName == packageName && it.activity == activityName }) {
            PreviewIgnoreDecision.IGNORE
        } else PreviewIgnoreDecision.ALLOW
    }
}

/** 被忽略的同一次请求永久失效；离开匹配页面也不能由延迟任务重新补开。 */
internal class PreviewOpenRequest(val origin: PreviewLaunchOrigin) {
    var ignored: Boolean = false
        private set

    fun allow(decision: PreviewIgnoreDecision): Boolean {
        if (origin.checkForeground && decision == PreviewIgnoreDecision.IGNORE) ignored = true
        return !ignored
    }

    fun discard() {
        if (origin.checkForeground) ignored = true
    }

    fun canCancel(onlyFiltered: Boolean): Boolean = !onlyFiltered || origin.checkForeground
}

/** 告警期间仅保留最新档位；页面规则只能丢弃左右转，回正或新指令才清除全部。 */
internal class DeferredPreviewOpen {
    private data class Pending(val request: PreviewOpenRequest, val open: () -> Unit)
    private var pending: Pending? = null

    fun defer(alarm: PreviewOpenRequest?, request: PreviewOpenRequest, open: (() -> Unit)?): Boolean {
        if (alarm == null || alarm.ignored) return false
        pending = open?.let { Pending(request, it) }
        return true
    }

    fun discard(onlyFiltered: Boolean): Boolean {
        val current = pending ?: return false
        if (!current.request.canCancel(onlyFiltered)) return false
        current.request.discard()
        pending = null
        return true
    }

    fun take(): (() -> Unit)? = pending?.open.also { pending = null }
}
