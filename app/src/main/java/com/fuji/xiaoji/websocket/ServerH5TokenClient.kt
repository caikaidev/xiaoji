package com.fuji.xiaoji.websocket

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** H5 参数与 WS 登录凭据分开；只透传 data.user，不记录响应或最终 URL。 */
internal class ServerH5TokenClient(private val client: OkHttpClient = defaultHttpClient) {
    fun fetch(baseUrl: String, equipCode: String, version: String): Map<String, String> {
        val codec = ServerPacketCodec.http()
        val body = JSONObject().put("type", "app").put("equipCode", equipCode)
            .put("timestamp", System.currentTimeMillis()).put("version", version)
        val request = Request.Builder().url(baseUrl.trimEnd('/') + "/app-api/app/token")
            .post(codec.body(body.toString())).build()
        return client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "H5 参数请求失败：HTTP ${response.code}" }
            parse(codec.read(response.body))
        }
    }

    fun fetchHomeUrl(homeUrl: String, baseUrl: String, equipCode: String, version: String): String {
        require(equipCode.isNotBlank()) { "无法获取设备标识" }
        val token = fetch(baseUrl, equipCode, version)["token"]
        check(!token.isNullOrBlank()) { "H5 参数响应缺少 token" }
        return appendToUrl(homeUrl, mapOf("token" to token, "equipCode" to equipCode))
    }

    companion object {
        private val defaultHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()

        fun parse(text: String): Map<String, String> {
            val result = JSONObject(text)
            check((result.opt("code") as? Number)?.toDouble() == 0.0) { "H5 参数请求被拒绝" }
            val user = result.optJSONObject("data")?.optJSONObject("user")
            checkNotNull(user) { "H5 参数响应缺少 user" }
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
