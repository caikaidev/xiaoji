package com.fuji.foundation.update

/** 优先使用最新响应，检查失败时才回退到仍有效的强制升级记录。 */
internal suspend fun resolveUpdatePrompt(
    required: UpdateResult.UpdateAvailable?,
    check: suspend () -> UpdateResult,
): UpdateResult {
    val latest = check()
    return if (latest is UpdateResult.Error && required != null) required else latest
}
