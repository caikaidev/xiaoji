package com.fuji.xiaoji.web

import java.net.URI
import java.util.Locale

/** App 内网页专用路由；只映射明确登记的页面，不接受类名或任意 Intent。 */
object NativePageRoute {
    enum class Destination { SETTINGS }
    sealed class Result {
        object NotNative : Result()
        object Unsupported : Result()
        data class Open(val destination: Destination) : Result()
    }

    private val destinations = mapOf("settings" to Destination.SETTINGS)

    fun resolve(url: String, isMainFrame: Boolean = true): Result {
        if (!url.substringBefore(':').equals("xiaoji", ignoreCase = true)) return Result.NotNative
        if (!isMainFrame) return Result.Unsupported
        val uri = runCatching { URI(url) }.getOrNull() ?: return Result.Unsupported
        if (uri.isOpaque || uri.rawUserInfo != null || uri.port != -1 ||
            uri.rawQuery != null || uri.rawFragment != null ||
            uri.rawPath.orEmpty() !in setOf("", "/")
        ) return Result.Unsupported
        // 使用原始 authority，拒绝编码、端口和多余分隔符造成的歧义。
        val destination = destinations[uri.rawAuthority?.lowercase(Locale.ROOT)]
            ?: return Result.Unsupported
        return Result.Open(destination)
    }
}
