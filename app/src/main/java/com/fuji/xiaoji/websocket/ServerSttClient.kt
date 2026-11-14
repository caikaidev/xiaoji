package com.fuji.xiaoji.websocket

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import timber.log.Timber

/** 识别结果通过 HTTP 上报，不依赖 WS 当前是否连接，也不自动重发指令。 */
internal class ServerSttClient(private val client: OkHttpClient = OkHttpClient.Builder()
    .retryOnConnectionFailure(false).followRedirects(false)
    .callTimeout(20, java.util.concurrent.TimeUnit.SECONDS).build(),
    private val codec: ServerPacketCodec = ServerPacketCodec.http(),
) {
    data class Result(val httpCode: Int, val businessCode: Int?, val elapsedMillis: Long) {
        val successful: Boolean get() = httpCode in 200..299 && businessCode == 0
    }

    fun submit(baseUrl: String, equipCode: String, version: String, text: String, requestId: String? = null) {
        check(test(baseUrl, equipCode, version, text, requestId).successful) { "识别结果请求失败或被服务器拒绝" }
    }

    suspend fun submitCancellable(baseUrl: String, equipCode: String, version: String, text: String, requestId: String,
        includeRequestId: Boolean = com.fuji.xiaoji.BuildConfig.WS_REQUEST_CORRELATION,
        callSessionId: String? = null) {
        require(equipCode.isNotBlank() && text.isNotBlank() && text.length <= 4000)
        val body = JSONObject().put("type", "app").put("equipCode", equipCode)
            .put("timestamp", System.currentTimeMillis()).put("version", version).put("content", text)
        if (includeRequestId) body.put("requestId", requestId)
        if (callSessionId != null) body.put("scene", "incoming_call").put("callSessionId", callSessionId)
        val request = Request.Builder().url(baseUrl.trimEnd('/') + "/app-api/app/stt")
            .post(codec.body(body.toString())).build()
        kotlinx.coroutines.suspendCancellableCoroutine<Unit> { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    continuation.resumeWith(kotlin.Result.failure(e))
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    continuation.resumeWith(runCatching { response.use {
                        check(it.isSuccessful) { "识别上报 HTTP 失败" }
                        val result = JSONObject(codec.read(it.body))
                        check((result.opt("code") as? Number)?.toDouble() == 0.0) { "识别上报业务失败" }
                        Timber.tag("HttpStt").i("识别结果已接受：requestId=%s", requestId)
                    } })
                }
            })
        }
    }

    /** 测试页面独立入口；允许选择截图中的 h5，正式语音上报仍固定 app。 */
    suspend fun testCancellable(baseUrl: String, equipCode: String, version: String, text: String, type: String): Result {
        require(type in setOf("app", "h5")) { "类型仅支持 app 或 h5" }
        require(text.isNotBlank() && text.length <= 4000) { "测试文本需为 1 至 4000 字符" }
        require(equipCode.isNotBlank()) { "无法获取本机设备号" }
        val started = System.nanoTime()
        val body = JSONObject().put("type", type).put("equipCode", equipCode)
            .put("timestamp", System.currentTimeMillis()).put("version", version).put("content", text)
        val request = Request.Builder().url(baseUrl.trimEnd('/') + "/app-api/app/stt")
            .post(codec.body(body.toString())).build()
        return kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    continuation.resumeWith(kotlin.Result.failure(e))
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    continuation.resumeWith(runCatching { response.use {
                        val result = runCatching { JSONObject(codec.read(it.body)) }.getOrNull()
                        val code = (result?.opt("code") as? Number)?.toDouble()
                        val integerCode = code?.takeIf { value -> value.isFinite() && value == value.toInt().toDouble() }?.toInt()
                        Result(it.code, integerCode, (System.nanoTime() - started) / 1_000_000)
                    } })
                }
            })
        }
    }

    fun test(baseUrl: String, equipCode: String, version: String, text: String, requestId: String? = null): Result {
        val started = System.nanoTime()
        require(text.isNotBlank() && text.length <= 4_000) { "识别文本为空或过长" }
        require(equipCode.isNotBlank()) { "设备标识为空" }
        val body = JSONObject().put("type", "app").put("equipCode", equipCode)
            .put("timestamp", System.currentTimeMillis()).put("version", version).put("content", text)
        if (requestId != null) body.put("requestId", requestId)
        val request = Request.Builder().url(baseUrl.trimEnd('/') + "/app-api/app/stt")
            .post(codec.body(body.toString())).build()
        Timber.tag("HttpStt").i("识别结果上报：POST %s 设备=%s 字数=%d", request.url, equipCode, text.length)
        return client.newCall(request).execute().use { response ->
            Timber.tag("HttpStt").i("识别结果响应：HTTP %d", response.code)
            val result = runCatching { JSONObject(codec.read(response.body)) }.getOrNull()
            val code = (result?.opt("code") as? Number)?.toInt()
            Timber.tag("HttpStt").i("识别结果业务响应：code=%s", code)
            Result(response.code, code, (System.nanoTime() - started) / 1_000_000)
        }
    }
}
