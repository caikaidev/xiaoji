package com.fuji.xiaoji.voice

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import timber.log.Timber

/**
 * 讯飞在线语音合成 WebSocket 客户端，输出 16k / 16bit / 单声道 PCM。
 * 文档：https://www.xfyun.cn/doc/tts/online_tts/API.html
 */
class XfTtsClient(private val http: OkHttpClient, private val config: VoiceConfig) {

    /** 阻塞合成，不能在主线程调用。成功返回 PCM，失败抛异常（含讯飞错误码）。 */
    fun synthesize(text: String, timeoutMs: Long = 8_000): ByteArray {
        val pcm = ByteArrayOutputStream()
        val latch = CountDownLatch(1)
        var error: String? = null
        val url = XfAuth.signedUrl(HOST, PATH, config.apiKey, config.apiSecret)
        val socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                val code = json.optInt("code", -1)
                if (code != 0) {
                    error = "合成失败（$code）${json.optString("message")}"
                    latch.countDown()
                    return
                }
                val data = json.optJSONObject("data") ?: return
                data.optString("audio").takeIf { it.isNotEmpty() }?.let { pcm.write(Base64.getDecoder().decode(it)) }
                if (data.optInt("status") == 2) {
                    webSocket.close(1000, null)
                    latch.countDown()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                error = "合成连接失败（${response?.code ?: t.message}）"
                latch.countDown()
            }
        })
        val request = JSONObject()
            .put("common", JSONObject().put("app_id", config.appId))
            .put(
                "business",
                JSONObject()
                    .put("aue", "raw")
                    .put("auf", "audio/L16;rate=16000")
                    .put("vcn", config.ttsVoice)
                    .put("tte", "UTF8")
                    .put("speed", 55)
                    .put("volume", 80),
            )
            .put(
                "data",
                JSONObject().put("status", 2)
                    .put("text", Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))),
            )
        socket.send(request.toString())
        val finished = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        socket.cancel()
        error?.let { throw IllegalStateException(it) }
        if (!finished) throw IllegalStateException("合成超时")
        Timber.d("TTS done: %d bytes", pcm.size())
        return pcm.toByteArray()
    }

    companion object {
        private const val HOST = "tts-api.xfyun.cn"
        private const val PATH = "/v2/tts"
    }
}
