package com.fuji.foundation.update

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * 拉取 update.json 并判断是否需要升级（迁移自 DuShan UpdateChecker）。
 */
class UpdateChecker(
    private val context: Context,
    private val config: UpdateConfig,
) {
    private val gson = Gson()

    suspend fun check(): UpdateResult = withContext(Dispatchers.IO) {
        val url = UpdatePreferences.resolveUrl(context, config)
        if (url.isBlank()) {
            Timber.d("No update url configured, skip")
            return@withContext UpdateResult.NoUpdate("no url")
        }
        try {
            Timber.d("Checking update from %s", url)
            val info = fetch(url) ?: return@withContext UpdateResult.Error("无法获取更新信息")
            val current = currentVersionCode()
            val deviceId = runCatching { config.deviceIdProvider(context) }.getOrNull()
            val result = UpdateDecider.decide(info, current, deviceId)
            Timber.i("Update check: current=%d remote=%s device=%s -> %s", current, info.versionCode, deviceId, result)
            result
        } catch (e: Exception) {
            Timber.w(e, "Update check failed")
            UpdateResult.Error(e.message ?: "检查更新失败")
        }
    }

    private fun fetch(url: String): UpdateInfo? {
        val request = Request.Builder()
            .url(url)
            // 避免 CDN / 代理缓存旧的 update.json
            .header("Cache-Control", "no-cache")
            .get()
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                Timber.w("Update request failed: HTTP %d", response.code)
                return null
            }
            val body = response.body?.string()
            if (body.isNullOrBlank()) {
                Timber.w("Update response body empty")
                return null
            }
            return gson.fromJson(body, UpdateInfo::class.java)
        }
    }

    private fun currentVersionCode(): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return PackageInfoCompat.getLongVersionCode(info)
    }

    private companion object {
        val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
        }
    }
}
