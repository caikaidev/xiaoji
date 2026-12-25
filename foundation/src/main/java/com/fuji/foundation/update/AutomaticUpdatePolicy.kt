package com.fuji.foundation.update

/** 无人值守升级仅允许版本号递增，并对同一目标节流。普通手动更新不使用本策略。 */
internal object AutomaticUpdatePolicy {
    const val RETRY_INTERVAL_MS = 10 * 60 * 1000L
    const val STALL_TIMEOUT_MS = 30 * 60 * 1000L

    /** 仅在持续无字节进展时超时；时钟回拨不误判。 */
    fun stalled(lastProgressAt: Long, now: Long): Boolean =
        lastProgressAt > 0L && now - lastProgressAt >= STALL_TIMEOUT_MS

    fun promptDue(deferredUntil: Long, now: Long): Boolean =
        deferredUntil <= now || deferredUntil - now > RETRY_INTERVAL_MS


    fun isNewer(currentVersion: Long, targetVersion: Long?): Boolean =
        targetVersion != null && targetVersion > currentVersion

    fun matchesArchive(currentVersion: Long, targetVersion: Long, archiveVersion: Long): Boolean =
        isNewer(currentVersion, targetVersion) && archiveVersion == targetVersion

    fun canAttempt(
        currentVersion: Long,
        targetVersion: Long,
        lastAttemptVersion: Long,
        lastAttemptAt: Long,
        now: Long,
    ): Boolean {
        if (!isNewer(currentVersion, targetVersion)) return false
        if (lastAttemptVersion != targetVersion || lastAttemptAt <= 0L) return true
        val age = now - lastAttemptAt
        return age < 0L || age >= RETRY_INTERVAL_MS
    }
}
