package com.fuji.xiaoji.voice

import java.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import timber.log.Timber

/**
 * 讯飞语音听写（流式版）WebSocket 客户端，一次 [start] 对应一句话。
 *
 * 音频为 16k / 16bit / 单声道 PCM，按 40ms（1280 字节）一帧送入；开启动态修正，
 * 中间结果经 [Listener.onPartial] 实时返回，服务端判断说完（vad_eos）后经 [Listener.onFinal] 返回整句。
 * 回调在 OkHttp 线程，调用方自行切线程。文档：https://www.xfyun.cn/doc/asr/voicedictation/API.html
 */
class XfIatClient(
    private val http: OkHttpClient,
    private val config: VoiceConfig,
    private val listener: Listener,
) {
    interface Listener {
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onError(message: String)
    }

    private var socket: WebSocket? = null
    private var firstFrame = true
    private var inputEnded = false
    @Volatile private var done = false
    private val result = IatResult()

    fun start() {
        val url = XfAuth.signedUrl(HOST, PATH, config.apiKey, config.apiSecret)
        // OkHttp 会在连接建立前缓存待发消息，start 后可以立即 write
        socket = http.newWebSocket(Request.Builder().url(url).build(), wsListener)
    }

    fun write(pcm: ByteArray) {
        val ws = socket ?: return
        if (inputEnded || done) return
        val data = JSONObject()
            .put("status", if (firstFrame) 0 else 1)
            .put("format", "audio/L16;rate=16000")
            .put("encoding", "raw")
            .put("audio", Base64.getEncoder().encodeToString(pcm))
        val frame = JSONObject().put("data", data)
        if (firstFrame) {
            frame.put("common", JSONObject().put("app_id", config.appId))
            frame.put(
                "business",
                JSONObject()
                    .put("language", "zh_cn")
                    .put("domain", "iat")
                    .put("accent", "mandarin")
                    .put("vad_eos", config.iatVadEos)
                    .put("dwa", "wpgs")
                    .put("ptt", 1),
            )
            firstFrame = false
        }
        ws.send(frame.toString())
    }

    /** 不再送音频，等服务端返回最终结果。 */
    fun endInput() {
        val ws = socket ?: return
        if (inputEnded || done) return
        inputEnded = true
        if (firstFrame) {
            // 一帧都没送过：直接结束
            finish(onFinal = true)
            return
        }
        val data = JSONObject().put("status", 2).put("format", "audio/L16;rate=16000")
            .put("encoding", "raw").put("audio", "")
        ws.send(JSONObject().put("data", data).toString())
    }

    fun cancel() {
        done = true
        socket?.cancel()
        socket = null
    }

    private fun finish(onFinal: Boolean, error: String? = null) {
        if (done) return
        done = true
        socket?.close(1000, null)
        socket = null
        if (error != null) listener.onError(error) else if (onFinal) listener.onFinal(result.text)
    }

    private val wsListener = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (done) return
            val json = runCatching { JSONObject(text) }.getOrNull() ?: return
            val code = json.optInt("code", -1)
            if (code != 0) {
                Timber.w("IAT error: %s", text)
                finish(onFinal = false, error = "听写失败（$code）${json.optString("message")}")
                return
            }
            val data = json.optJSONObject("data") ?: return
            data.optJSONObject("result")?.let { listener.onPartial(result.accept(it)) }
            if (data.optInt("status") == 2) finish(onFinal = true)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (done) return
            Timber.w(t, "IAT socket failed (http %s)", response?.code)
            val reason = when (response?.code) {
                401, 403 -> "听写鉴权失败（${response.code}），请确认讯飞控制台已开通语音听写"
                null -> "听写连接失败：${t.message}"
                else -> "听写连接失败（${response.code}）"
            }
            finish(onFinal = false, error = reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            // 服务端先关了连接但没给最终结果：按已有文字结束
            finish(onFinal = true)
        }
    }

    companion object {
        private const val HOST = "iat-api.xfyun.cn"
        private const val PATH = "/v2/iat"
    }
}
