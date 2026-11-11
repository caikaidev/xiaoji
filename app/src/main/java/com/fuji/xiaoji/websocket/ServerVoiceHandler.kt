package com.fuji.xiaoji.websocket

import android.content.Context
import com.fuji.xiaoji.voice.VoiceAnswer
import com.fuji.xiaoji.voice.VoiceQueryHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import timber.log.Timber

/** 唤起后的识别文本通过 HTTP 上报；WS 生命周期由常驻服务独立管理。 */
object ServerVoiceHandler : VoiceQueryHandler {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val generation = AtomicLong()
    @Volatile private var job: Job? = null
    private lateinit var app: Context
    private val client = ServerSttClient()

    fun init(context: Context) {
        app = context.applicationContext
    }

    override fun onWake() = Unit

    override fun cancelPending() {
        generation.incrementAndGet()
        job?.cancel()
        job = null
    }

    override fun onQuery(text: String, respond: (VoiceAnswer) -> Unit) {
        cancelPending()
        val token = generation.get()
        job = scope.launch {
            if (generation.get() != token) return@launch
            try {
                withContext(Dispatchers.IO) {
                    val equipCode = android.provider.Settings.Secure.getString(
                        app.contentResolver, android.provider.Settings.Secure.ANDROID_ID).orEmpty()
                    client.submit(com.fuji.xiaoji.BuildConfig.HTTP_URL, equipCode,
                        com.fuji.xiaoji.BuildConfig.VERSION_NAME, text)
                }
                if (generation.get() == token) respond(VoiceAnswer(""))
            } catch (e: CancellationException) {
                throw e
            } catch (e: VoiceServerException) {
                if (generation.get() == token) {
                    Timber.tag("WsVoiceDiag").i("event=failed round=%d", token)
                    respond(VoiceAnswer(e.userMessage))
                }
            } catch (error: Exception) {
                Timber.tag("HttpStt").w("识别结果上报失败：%s", error.javaClass.simpleName)
                if (generation.get() == token) {
                    Timber.tag("WsVoiceDiag").i("event=internal_error round=%d", token)
                    respond(VoiceAnswer("服务器语音处理失败，请稍后重试"))
                }
            }
        }
    }

}
