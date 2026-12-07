package com.fuji.xiaoji.websocket

import android.content.Context
import com.fuji.xiaoji.voice.VoiceAnswer
import com.fuji.xiaoji.voice.VoiceQueryHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import timber.log.Timber

/** 唤起后的识别文本通过 HTTP 上报；WS 生命周期由常驻服务独立管理。 */
object ServerVoiceHandler : VoiceQueryHandler {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val generation = AtomicLong()
    @Volatile private var job: Job? = null
    private lateinit var app: Context
    private val client = ServerSttClient()
    private val tracker = VoiceRequestTracker.shared
    @Volatile private var requestId: String? = null

    fun init(context: Context) {
        app = context.applicationContext
    }

    override fun onWake() { ServerWebSocket.ensureConnected("wake") }

    override fun cancelAccepted() {
        requestId?.let { tracker.cancel(it, includeReceived = true) }
        cancelPending()
    }

    override fun cancelPending() {
        requestId?.let { tracker.cancel(it) }
        requestId = null
        generation.incrementAndGet()
        job?.cancel()
        job = null
    }

    override fun onQuery(text: String, respond: (VoiceAnswer) -> Unit) {
        cancelPending()
        val token = generation.get()
        val id = java.util.UUID.randomUUID().toString()
        requestId = id
        tracker.begin(id)
        job = scope.launch {
            if (generation.get() != token) return@launch
            try {
                val equipCode = android.provider.Settings.Secure.getString(
                    app.contentResolver, android.provider.Settings.Secure.ANDROID_ID).orEmpty()
                client.submitCancellable(ServerEndpointSettings.httpUrl(app), equipCode,
                    com.fuji.xiaoji.BuildConfig.VERSION_NAME, text, id)
                val correlated = com.fuji.xiaoji.BuildConfig.WS_REQUEST_CORRELATION
                tracker.submitted(id, correlated)
                if (!correlated) {
                    if (generation.get() == token) respond(VoiceAnswer("识别已上报，请查看下发指令的执行结果"))
                    return@launch
                }
                kotlinx.coroutines.withTimeout(15_000) { tracker.awaitReceipt(id) }
                if (com.fuji.xiaoji.voice.HomeVoiceRuntime.enabled) {
                    if (generation.get() == token) respond(VoiceAnswer("服务器指令已接收，请查看执行结果"))
                    return@launch
                }
                val result = kotlinx.coroutines.withTimeoutOrNull(15_000) {
                    tracker.records.first { records ->
                        records.any { it.id == id && it.stage in setOf("completed", "failed") }
                    }.first { it.id == id }
                }
                if (generation.get() == token) {
                    respond(VoiceAnswer(result?.outcome ?: "指令已收到，执行结果等待超时"))
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                tracker.cancel(id, "timeout")
                if (generation.get() == token) respond(VoiceAnswer("识别已上报，但未收到关联指令，请稍后重试"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: VoiceServerException) {
                if (generation.get() == token) {
                    Timber.tag("WsVoiceDiag").i("event=failed round=%d", token)
                    respond(VoiceAnswer(e.userMessage))
                }
            } catch (error: Exception) {
                tracker.finished(id, "语音上报失败", false)
                Timber.tag("HttpStt").w("识别结果上报失败：%s", error.javaClass.simpleName)
                if (generation.get() == token) {
                    Timber.tag("WsVoiceDiag").i("event=internal_error round=%d", token)
                    respond(VoiceAnswer("服务器语音处理失败，请稍后重试"))
                }
            }
        }
    }

}
