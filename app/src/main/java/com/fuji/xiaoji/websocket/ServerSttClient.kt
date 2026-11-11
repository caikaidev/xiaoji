package com.fuji.xiaoji.websocket

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import timber.log.Timber

/** 识别结果通过 HTTP 上报，不依赖 WS 当前是否连接，也不自动重发指令。 */
internal class ServerSttClient(private val client: OkHttpClient = OkHttpClient.Builder()
    .retryOnConnectionFailure(false).followRedirects(false)
    .callTimeout(20, java.util.concurrent.TimeUnit.SECONDS).build()) {
    data class Result(val httpCode: Int, val businessCode: Int?, val elapsedMillis: Long) {
        val successful: Boolean get() = httpCode in 200..299 && businessCode == 0
    }

    fun submit(baseUrl: String, equipCode: String, version: String, text: String) {
        check(test(baseUrl, equipCode, version, text).successful) { "识别结果请求失败或被服务器拒绝" }
    }

    fun test(baseUrl: String, equipCode: String, version: String, text: String): Result {
        val started = System.nanoTime()
        require(text.isNotBlank() && text.length <= 4_000) { "识别文本为空或过长" }
        require(equipCode.isNotBlank()) { "设备标识为空" }
        val body = JSONObject().put("type", "app").put("equipCode", equipCode)
            .put("timestamp", System.currentTimeMillis()).put("version", version).put("content", text)
        val request = Request.Builder().url(baseUrl.trimEnd('/') + "/app-api/app/stt")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        Timber.tag("HttpStt").i("识别结果上报：POST %s 设备=%s 字数=%d", request.url, equipCode, text.length)
        return client.newCall(request).execute().use { response ->
            Timber.tag("HttpStt").i("识别结果响应：HTTP %d", response.code)
            val result = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
            val code = (result?.opt("code") as? Number)?.toInt()
            Timber.tag("HttpStt").i("识别结果业务响应：code=%s", code)
            Result(response.code, code, (System.nanoTime() - started) / 1_000_000)
        }
    }
}
