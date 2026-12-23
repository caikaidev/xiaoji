package com.fuji.xiaoji.websocket

import com.fuji.xiaoji.BuildConfig
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 使用设备码获取 WebSocket 和 H5 所需的参数，不记录响应或最终 URL。 */
internal class ServerDeviceTokenClient(
    private val client: OkHttpClient = defaultHttpClient,
    private val clientType: String = BuildConfig.CLIENT_TYPE,
    private val onToken: ((String, String) -> Unit)? = null,
) {
    fun fetch(
        baseUrl: String,
        equipCode: String,
        version: String,
        clientType: String = this.clientType,
    ): Map<String, String> {
        require(equipCode.isNotBlank()) { "无法获取设备标识" }
        val codec = ServerPacketCodec.http()
        val body = JSONObject().put("type", "app").put("equipCode", equipCode)
            .put("timestamp", System.currentTimeMillis()).put("version", version)
        if (clientType.isNotBlank()) body.put("client_type", clientType)
        val request = Request.Builder().url(baseUrl.trimEnd('/') + "/app-api/app/token")
            .post(codec.body(body.toString())).build()
        val parameters = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw DeviceTokenHttpException(response.code)
            parse(codec.read(response.body))
        }
        val token = parameters["token"]
        if (BuildConfig.FLAVOR == "xiaoji" && !token.isNullOrBlank()) {
            onToken?.invoke(baseUrl, equipCode)
        }
        return parameters
    }

    fun fetchHomeUrl(
        homeUrl: String,
        baseUrl: String,
        equipCode: String,
        version: String,
        clientType: String = this.clientType,
    ): String = appendToUrl(homeUrl, fetchAccessParameters(baseUrl, equipCode, version, clientType))

    fun fetchWebSocketUrl(
        wsUrl: String,
        baseUrl: String,
        equipCode: String,
        version: String,
        clientType: String = this.clientType,
    ): String {
        val wsScheme = wsUrl.substringBefore("://")
        val httpScheme = if (wsScheme == "wss") "https" else "http"
        val httpUrl = wsUrl.replaceFirst("$wsScheme://", "$httpScheme://")
        // 司机端由专用路径区分，握手只追加令牌和设备码。取令牌和 H5 仍传客户端类型。
        val parameters = fetchAccessParameters(baseUrl, equipCode, version, clientType)
        return appendToUrl(httpUrl, parameters - "client_type")
            .replaceFirst("$httpScheme://", "$wsScheme://")
    }

    private fun fetchAccessParameters(
        baseUrl: String,
        equipCode: String,
        version: String,
        clientType: String,
    ): Map<String, String> {
        val token = fetch(baseUrl, equipCode, version, clientType)["token"]
        check(!token.isNullOrBlank()) { "设备令牌响应缺少 token" }
        return buildMap { put("token", token); put("equipCode", equipCode); if (clientType.isNotBlank()) put("client_type", clientType) }
    }

    companion object {
        private val defaultHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()

        fun parse(text: String): Map<String, String> {
            val result = JSONObject(text)
            check((result.opt("code") as? Number)?.toDouble() == 0.0) { "设备令牌请求被拒绝" }
            val user = result.optJSONObject("data")?.optJSONObject("user")
            checkNotNull(user) { "设备令牌响应缺少 user" }
            return buildMap {
                user.keys().forEach { key ->
                    // 空字符串保留；JSON null 没有可用值，跳过。对象和数组保留 JSON 文本。
                    if (!user.isNull(key)) put(key, user.get(key).toString())
                }
            }
        }

        fun appendToUrl(url: String, parameters: Map<String, String>): String {
            if (parameters.isEmpty()) return url
            return url.toHttpUrl().newBuilder().apply {
                // 同名键以接口最新值为准，防止旧 token 或重复参数造成 H5 取错值。
                parameters.forEach { (key, value) -> setQueryParameter(key, value) }
            }.build().toString()
        }
    }
}

internal class DeviceTokenHttpException(val statusCode: Int) :
    IllegalStateException("设备令牌请求失败：HTTP $statusCode")
