package com.fuji.xiaoji.voice

import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 讯飞开放平台 WebSocket 接口鉴权（语音听写、在线合成通用）：
 * 用 APISecret 对 `host / date / request-line` 做 HMAC-SHA256 签名，拼到 URL 参数里。
 */
object XfAuth {

    /** 生成带鉴权参数的 wss 地址，例如 `wss://iat-api.xfyun.cn/v2/iat?authorization=...&date=...&host=...`。 */
    fun signedUrl(host: String, path: String, apiKey: String, apiSecret: String, date: Date = Date()): String {
        val dateText = rfc1123(date)
        val origin = "host: $host\ndate: $dateText\nGET $path HTTP/1.1"
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(apiSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        }
        val signature = Base64.getEncoder().encodeToString(mac.doFinal(origin.toByteArray(Charsets.UTF_8)))
        val authorizationOrigin =
            "api_key=\"$apiKey\", algorithm=\"hmac-sha256\", headers=\"host date request-line\", signature=\"$signature\""
        val authorization = Base64.getEncoder().encodeToString(authorizationOrigin.toByteArray(Charsets.UTF_8))
        return "wss://$host$path?authorization=${encode(authorization)}&date=${encode(dateText)}&host=${encode(host)}"
    }

    internal fun rfc1123(date: Date): String =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(date)

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}
