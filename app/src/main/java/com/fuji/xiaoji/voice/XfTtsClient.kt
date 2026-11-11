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
    private val smart get() = config.smartTtsVoice.isNotBlank()
    internal val cacheProfile get() = "${if (smart) "smart:${config.smartTtsVoice}" else "standard:${config.ttsVoice}"}|speed=$NORMAL_SPEED|pcm16k"

    /** 阻塞合成，不能在主线程调用。成功返回 PCM，失败抛异常（含讯飞错误码）。 */
    fun synthesize(text: String, timeoutMs: Long = if (smart) 30_000 else 8_000,
        onAudio: ((ByteArray) -> Unit)? = null): ByteArray {
        val pcm = ByteArrayOutputStream()
        val started = System.nanoTime()
        var totalBytes = 0
        fun accept(bytes: ByteArray) {
            if (bytes.isEmpty()) return
            check(totalBytes + bytes.size <= 8 * 1024 * 1024) { "合成音频超过大小限制" }
            if (totalBytes == 0) Timber.tag("WsTts").i("首包音频：elapsedMs=%d", (System.nanoTime() - started) / 1_000_000)
            totalBytes += bytes.size
            if (onAudio == null) pcm.write(bytes) else onAudio(bytes)
        }
        val latch = CountDownLatch(1)
        var error: String? = null
        val url = XfAuth.signedUrl(if (smart) SmartTtsProtocol.HOST else HOST,
            if (smart) SmartTtsProtocol.PATH else PATH, config.apiKey, config.apiSecret)
        val socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    if (smart) {
                        val frame = SmartTtsProtocol.response(text)
                        check(frame.code == 0) {
                            "超拟人合成失败（讯飞 code=${frame.code}）：${safeDetail(frame.message)}"
                        }
                        accept(frame.audio)
                        if (frame.finished) {
                            latch.countDown()
                            webSocket.close(1000, null)
                        }
                        return
                    }
                    val json = JSONObject(text)
                    val code = json.optInt("code", -1)
                    check(code == 0) { "合成失败（讯飞 code=$code）：${safeDetail(json.optString("message"))}" }
                    val data = json.optJSONObject("data") ?: return
                    data.optString("audio").takeIf { it.isNotEmpty() }?.let { accept(Base64.getDecoder().decode(it)) }
                    if (data.optInt("status") == 2) {
                        latch.countDown()
                        webSocket.close(1000, null)
                    }
                } catch (failure: Exception) {
                    error = if (failure is IllegalStateException) safeDetail(failure.message.orEmpty())
                        else "合成音频处理失败（${failure.javaClass.simpleName}）"
                    latch.countDown()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (latch.count > 0) {
                    error = "合成连接提前关闭（code=$code）"
                    latch.countDown()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val detail = runCatching {
                    response?.body?.source()?.let { source ->
                        source.request(2049)
                        if (source.buffer.size <= 2048) safeDetail(source.readUtf8()) else "响应正文过长"
                    }
                }.getOrNull().orEmpty()
                error = "合成连接失败（HTTP=${response?.code ?: "无"}，异常=${t.javaClass.simpleName}）：$detail"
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
                    // 讯飞标准语速为 50，保持正常语速，不额外加速。
                    .put("speed", NORMAL_SPEED)
                    .put("volume", 80),
            )
            .put(
                "data",
                JSONObject().put("status", 2)
                    .put("text", Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))),
            )
        val payload = if (smart) SmartTtsProtocol.request(config.appId, config.smartTtsVoice, text) else request
        socket.send(payload.toString())
        try {
            val finished = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            error?.let { throw IllegalStateException(it) }
            if (!finished) throw IllegalStateException("合成超时（等待 ${timeoutMs}ms）")
            Timber.tag("WsTts").i("合成完成：engine=%s voice=%s bytes=%d", if (smart) "smart" else "standard",
                if (smart) config.smartTtsVoice else config.ttsVoice, totalBytes)
            return pcm.toByteArray()
        } finally {
            // 取消等待或线程中断也必须回收合成连接。
            socket.cancel()
        }
    }

    /** 仅保留诊断原因，屏蔽服务端可能回显的签名地址与凭据。 */
    private fun safeDetail(value: String): String {
        var detail = value
        for (secret in listOf(config.apiKey, config.apiSecret).filter { it.isNotBlank() })
            detail = detail.replace(secret, "[已脱敏]")
        return detail.replace(Regex("https?://[^\\s\"]+"), "[地址已脱敏]")
            .replace(Regex("(?i)(authorization|signature|api_key|token)[=:\"\\s]+[^\\s,}]+"), "$1=[已脱敏]")
            .replace('\n', ' ').replace('\r', ' ').take(300)
    }

    companion object {
        internal const val NORMAL_SPEED = 50
        private const val HOST = "tts-api.xfyun.cn"
        private const val PATH = "/v2/tts"
    }
}
