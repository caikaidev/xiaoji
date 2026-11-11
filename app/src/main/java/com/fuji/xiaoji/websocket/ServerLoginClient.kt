package com.fuji.xiaoji.websocket

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import timber.log.Timber

/** 业务登录协议；阻塞请求由调用方放到 IO 线程，禁止记录凭据和响应原文。 */
internal class ServerLoginClient(private val client: OkHttpClient) {
    fun login(baseUrl: String, equipCode: String): String {
        val body = JSONObject().put("timestamp", System.currentTimeMillis())
            .put("username", "bjh").put("password", "123456").put("equipCode", equipCode)
        val request = Request.Builder().url(baseUrl.trimEnd('/') + "/app-api/app/login")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        Timber.tag("ServerLogin").i("登录请求：%s %s", request.method, request.url)
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw LoginHttpException(response.code)
            val result = JSONObject(response.body?.string().orEmpty())
            check(result.optInt("code", -1) == 0) { "登录被服务器拒绝" }
            result.getJSONObject("data").getJSONObject("user").getString("token")
                .also { check(it.isNotBlank()) { "登录令牌为空" } }
        }
    }

    companion object {
        fun authenticatedUrl(wsUrl: String, token: String, equipCode: String): String =
            wsUrl.replaceFirst("ws://", "http://").replaceFirst("wss://", "https://")
                .toHttpUrl().newBuilder().setQueryParameter("token", token)
                .setQueryParameter("equipCode", equipCode).build().toString()
                .replaceFirst("http://", "ws://").replaceFirst("https://", "wss://")
    }
}

/** 仅携带状态码，避免异常日志泄露请求和响应中的凭据。 */
internal class LoginHttpException(val statusCode: Int) : IllegalStateException("登录请求失败：HTTP $statusCode")
