package com.fuji.xiaoji.websocket

import android.app.KeyguardManager
import android.content.Context
import com.fuji.xiaoji.assistant.CommandRouter
import com.fuji.xiaoji.camera.CameraPreviewController
import com.fuji.xiaoji.voice.HomeVoiceRuntime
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

/** WS 负责决策，Native 负责验证和执行；首页只展示 voice.state，不参与语音决策。 */
object ServerVoiceHandler : VoiceQueryHandler {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val generation = AtomicLong()
    @Volatile private var job: Job? = null
    private lateinit var app: Context
    private lateinit var router: CommandRouter
    private val client = VoiceServerClient(ServerWebSocket.state, ServerWebSocket.messages,
        ServerWebSocket.revision, { text, id -> ServerWebSocket.send(text, id) },
        ensureConnected = { ServerWebSocket.ensureConnected("request") })

    fun init(context: Context) {
        app = context.applicationContext
        router = CommandRouter(app)
    }

    override fun onWake() = ServerWebSocket.ensureConnected("wake")

    override fun cancelPending() {
        generation.incrementAndGet()
        job?.cancel()
        job = null
    }

    override fun onQuery(text: String, respond: (VoiceAnswer) -> Unit) {
        cancelPending()
        val token = generation.get()
        val revision = ServerWebSocket.revision.value
        job = scope.launch {
            if (generation.get() != token) return@launch
            try {
                val config = ServerWebSocket.configuration(app)
                if (config.url.isBlank()) throw VoiceServerException("请先在设置中配置服务器地址")
                if (!config.enabled) throw VoiceServerException("WS 连接开关已关闭，请先在设置中启用")
                Timber.tag("WsVoiceDiag").i("event=request round=%d", token)
                val reply = client.request(text, revision)
                val valid = { generation.get() == token && client.isCurrent(reply) }
                val answer = withContext(Dispatchers.IO) { prepare(reply.decision) }
                if (valid()) {
                    Timber.tag("WsVoiceDiag").i("event=response round=%d", token)
                    respond(VoiceAnswer(answer.text, answer.action, answer.actionDelayMs, valid))
                } else if (generation.get() == token) {
                    respond(VoiceAnswer("连接状态已变化，本轮操作已取消，请重新说一次"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: VoiceServerException) {
                if (generation.get() == token) {
                    Timber.tag("WsVoiceDiag").i("event=failed round=%d", token)
                    respond(VoiceAnswer(e.userMessage))
                }
            } catch (_: Exception) {
                if (generation.get() == token) {
                    Timber.tag("WsVoiceDiag").i("event=internal_error round=%d", token)
                    respond(VoiceAnswer("服务器语音处理失败，请稍后重试"))
                }
            }
        }
    }

    private fun prepare(decision: VoiceServerProtocol.Decision): VoiceAnswer = when (decision) {
        is VoiceServerProtocol.Decision.Builtin -> router.execute(decision.command)
        is VoiceServerProtocol.Decision.Camera -> VoiceAnswer(decision.say, Runnable {
            // 与现有 H5 摄像头入口一致；此阶段不接受后台车况推送。
            if (app.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return@Runnable
            if (!HomeVoiceRuntime.homeVisible && !CameraPreviewController.state.value.visible) return@Runnable
            if (decision.mode == null) CameraPreviewController.close()
            else CameraPreviewController.open(app, decision.mode)
        })
    }
}
