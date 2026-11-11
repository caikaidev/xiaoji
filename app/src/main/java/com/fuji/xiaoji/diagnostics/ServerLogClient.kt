package com.fuji.xiaoji.diagnostics

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 业务服务器日志接口；请求与轮询协程绑定，取消发生在请求登记前也能阻止发送。 */
internal class ServerLogClient(
    private val baseUrl: String,
    private val equipCode: String,
    private val version: String,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS).build(),
) {
    init { require(equipCode.isNotBlank()) { "设备编号为空" } }

    suspend fun checkUpload(): Boolean {
        val request = Request.Builder().url(endpoint("checkUploadLog"))
            .post(metadata().toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        val data = execute(request).optJSONObject("data")
        return when (data?.opt("upload")) {
            "1" -> true
            "0" -> false
            else -> throw IOException("日志检查响应缺少有效上传标志")
        }
    }

    suspend fun upload(file: File) {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("data", metadata().toString())
            .addFormDataPart("file", file.name, file.asRequestBody("application/zip".toMediaType())).build()
        execute(Request.Builder().url(endpoint("uploadLog")).post(body).build())
    }

    private fun endpoint(action: String) = baseUrl.trimEnd('/') + "/app-api/app/$action"

    private fun metadata() = JSONObject().put("type", "app").put("equipCode", equipCode)
        .put("timestamp", System.currentTimeMillis()).put("version", version)

    private suspend fun execute(request: Request): JSONObject = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        // 先绑定取消，再登记请求，关闭 cancelAll 无法覆盖的登记时间窗口。
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWith(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching { response.use { parse(it) } })
            }
        })
    }

    private fun parse(response: Response): JSONObject {
        if (!response.isSuccessful) throw IOException("日志接口 HTTP ${response.code}")
        val source = response.body?.source() ?: throw IOException("日志接口响应为空")
        source.request(65_537)
        if (source.buffer.size > 65_536) throw IOException("日志接口响应过大")
        val result = try { JSONObject(source.readUtf8()) }
        catch (e: org.json.JSONException) { throw IOException("日志接口响应格式错误") }
        val code = result.opt("code") as? Number
        if (code?.toDouble() != 0.0) throw IOException("日志接口业务状态未成功")
        return result
    }
}
