package com.fuji.xiaoji.assistant

import android.content.Context
import com.fuji.xiaoji.voice.VoiceAnswer
import com.fuji.xiaoji.voice.VoiceQueryHandler
import java.io.IOException
import java.io.InterruptedIOException
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import timber.log.Timber

/**
 * 语音助手：一句话 → 大模型解析成指令（[CommandInterpreter]）→ 执行（[CommandRouter]）。
 * 在 [com.fuji.xiaoji.XiaojiApp] 里初始化并设为 [com.fuji.xiaoji.voice.VoiceController.queryHandler]。
 */
object Assistant : VoiceQueryHandler {

    val config: AssistantConfig = AssistantConfig.fromBuild()

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "xiaoji-assistant") }
    private var interpreter: CommandInterpreter? = null
    private lateinit var router: CommandRouter

    fun init(context: Context) {
        router = CommandRouter(context)
        if (config.isConfigured) {
            val http = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
            interpreter = GeminiInterpreter(http, config, CommandCatalog.DEFAULT)
        } else {
            Timber.w("Gemini API key not configured, assistant disabled")
        }
    }

    override fun onQuery(text: String, respond: (VoiceAnswer) -> Unit) {
        worker.execute { respond(handle(text)) }
    }

    private fun handle(text: String): VoiceAnswer {
        val interpreter = interpreter ?: return VoiceAnswer("未配置大模型密钥")
        val command = try {
            interpreter.interpret(text)
        } catch (e: Exception) {
            Timber.e(e, "Interpret failed: %s", text)
            return VoiceAnswer(describe(e))
        }
        return router.execute(command)
    }

    private fun describe(e: Exception): String = when (e) {
        is UnknownHostException -> "网络不通，连不上大模型"
        is InterruptedIOException -> "大模型响应超时，请再说一次"
        is IOException -> e.message ?: "网络请求失败"
        else -> "没能理解，请再说一次"
    }
}
