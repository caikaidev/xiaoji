package com.fuji.xiaoji.phone

import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.websocket.ServerPacketCodec
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 后端对司机端来电的决策结果；默认不开启，避免干扰司机私人电话。 */
internal data class IncomingCallDecision(
    val enableAnswer: Boolean,
    val announcement: String? = null,
    val listen: Boolean = false,
)

/**
 * 司机端来电上报接口：手机来电时上报至后端，等待后端返回是否开启语音接听/拒接。
 * 不重试、短超时，不记录电话号码或联系人明文日志。
 */
internal class ServerIncomingCallClient(
    private val client: OkHttpClient = defaultHttpClient,
    private val codec: ServerPacketCodec = ServerPacketCodec.http(),
    private val clientType: String = BuildConfig.CLIENT_TYPE,
    private val path: String = BuildConfig.INCOMING_CALL_PATH,
) {
    fun report(
        baseUrl: String,
        equipCode: String,
        version: String,
        phone: String?,
        callerName: String? = null,
        clientType: String = this.clientType,
    ): IncomingCallDecision {
        val request = buildRequest(baseUrl, equipCode, version, phone, callerName, clientType)
        return client.newCall(request).execute().use(::parseResponse)
    }

    suspend fun reportCancellable(
        baseUrl: String,
        equipCode: String,
        version: String,
        phone: String?,
        callerName: String? = null,
        clientType: String = this.clientType,
    ): IncomingCallDecision {
        val request = buildRequest(baseUrl, equipCode, version, phone, callerName, clientType)
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Timber.tag("CellularCallDiag").w(
                        "event=incoming_report_transport_failed error=%s cancelled=%s",
                        e.javaClass.simpleName, call.isCanceled(),
                    )
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching { response.use(::parseResponse) })
                }
            })
        }
    }

    private fun buildRequest(
        baseUrl: String,
        equipCode: String,
        version: String,
        phone: String?,
        callerName: String?,
        clientType: String,
    ): Request {
        require(equipCode.isNotBlank()) { "设备编号为空" }
        val body = JSONObject()
            .put("type", "app")
            .put("equipCode", equipCode)
            .put("timestamp", System.currentTimeMillis())
            .put("version", version)
        if (clientType.isNotBlank()) body.put("client_type", clientType)
        val cleanPhone = phone?.trim().orEmpty()
        if (cleanPhone.isNotBlank()) body.put("phone", cleanPhone)
        val cleanCaller = callerName?.trim().orEmpty()
        if (cleanCaller.isNotBlank()) body.put("callerName", cleanCaller)
        val endpoint = baseUrl.trimEnd('/') + "/" + path.trimStart('/')
        val request = Request.Builder()
            .url(endpoint)
            .post(codec.body(body.toString()))
            .build()
        Timber.tag("CellularCallDiag").i(
            "event=incoming_report_request method=POST path=%s hasPhone=%s hasCaller=%s",
            request.url.encodedPath,
            cleanPhone.isNotBlank(), cleanCaller.isNotBlank(),
        )
        return request
    }

    private fun parseResponse(response: Response): IncomingCallDecision {
        Timber.tag("CellularCallDiag").i("event=incoming_report_response http=%d", response.code)
        if (!response.isSuccessful) throw IOException("来电上报 HTTP ${response.code}")
        val raw = codec.read(response.body)
        return parse(raw)
    }

    companion object {
        private val defaultHttpClient = OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(4, TimeUnit.SECONDS)
            .build()

        fun parse(text: String): IncomingCallDecision {
            val result = try {
                JSONObject(text)
            } catch (e: JSONException) {
                Timber.tag("CellularCallDiag").w("event=incoming_report_invalid_json")
                throw IOException("来电上报响应格式错误", e)
            }
            val code = result.opt("code") as? Number
            Timber.tag("CellularCallDiag").i("event=incoming_report_business code=%s", code ?: "invalid")
            if (code?.toDouble() != 0.0) throw IOException("来电上报业务状态未成功")
            if (!result.has("data") || result.isNull("data")) {
                return IncomingCallDecision(enableAnswer = false)
            }
            val data = result.optJSONObject("data") ?: run {
                Timber.tag("CellularCallDiag").w("event=incoming_report_invalid_data")
                throw IOException("来电上报 data 格式错误")
            }
            val listen = data.optionalFlag("listen") ?: false
            val enableAnswer = data.optionalFlag("enableAnswer", "voiceAnswer", "answerEnabled", "enabled")
                ?: listen
            val announcement = listOf("content", "ttsContent", "message", "announcement")
                .firstNotNullOfOrNull { key ->
                    (data.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 1_000 }
                }
            return IncomingCallDecision(
                enableAnswer = enableAnswer,
                announcement = announcement,
                listen = listen,
            )
        }

        private fun JSONObject.optionalFlag(vararg keys: String): Boolean? {
            for (key in keys) {
                if (!has(key) || isNull(key)) continue
                return when (val raw = opt(key)) {
                    is Boolean -> raw
                    is Number -> raw.toInt() != 0
                    is String -> raw.equals("true", ignoreCase = true) || raw == "1"
                    else -> false
                }
            }
            return null
        }
    }
}
