package com.fuji.xiaoji.location

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.round
import kotlin.math.roundToInt

/** 定位使用 JSON 上报；阻塞调用须在上传线程执行，日志不记录具体位置。 */
internal class ServerBdsClient(private val client: OkHttpClient = OkHttpClient.Builder()
    .retryOnConnectionFailure(false).followRedirects(false)
    .callTimeout(15, TimeUnit.SECONDS).build()) {

    fun submit(baseUrl: String, equipCode: String, version: String, sample: PendingLocation): Boolean {
        if (equipCode.isBlank()) return false
        // Android 原始速度单位为 m/s，接口沿用整数 km/h；无速度读数时填零。
        val speed = sample.speedMps?.takeIf { it.isFinite() && it >= 0f }
            ?.let { (it.toDouble() * 3.6).roundToInt() } ?: 0
        val body = JSONObject().put("type", "app").put("equipCode", equipCode)
            .put("version", version).put("timestamp", sample.capturedAtMillis)
            .put("lngWgs", round(sample.longitude * 1_000_000) / 1_000_000)
            .put("latWgs", round(sample.latitude * 1_000_000) / 1_000_000)
            .put("speed", speed)
        val request = Request.Builder().url(baseUrl.trimEnd('/') + "/app-api/app/bds")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return try {
            client.newCall(request).execute().use { response ->
                val result = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
                val code = result?.opt("code") as? Number
                val successful = response.isSuccessful && code?.toDouble() == 0.0
                if (!successful) Timber.tag("HttpBds").w("定位上传未确认：HTTP %d，code=%s", response.code, code)
                successful
            }
        } catch (e: IOException) {
            Timber.tag("HttpBds").w("定位上传网络失败：%s", e.javaClass.simpleName)
            false
        }
    }
}
