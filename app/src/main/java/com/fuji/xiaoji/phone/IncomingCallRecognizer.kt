package com.fuji.xiaoji.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.fuji.xiaoji.voice.AudioCapture
import com.fuji.xiaoji.voice.VoiceConfig
import com.fuji.xiaoji.voice.XfIatClient
import okhttp3.OkHttpClient
import timber.log.Timber

/**
 * 来电专用短句听写：只消费讯飞最终结果，不经过 LLM、HTTP 业务接口或 WS。
 * 一通来电共用一次录音；讯飞每段听写有独立连接。迟到回调按来电及听写段过滤。
 */
internal class IncomingCallRecognizer(
    private val context: Context,
    private val onAnswered: () -> Unit,
    private val onRecognized: (String, Boolean) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onRejected: (() -> Unit)? = null,
) {
    private val main = Handler(Looper.getMainLooper())
    private val config by lazy { VoiceConfig.fromBuild() }
    private val http by lazy { OkHttpClient() }
    private var generation = 0
    private var segment = 0
    private var active = false
    val isActive: Boolean get() = active
    private var ending = false
    private var recorder: AudioCapture? = null
    private var iat: XfIatClient? = null
    private var frames = 0
    private val listenTimeout = Runnable { finishInput() }
    private val finalTimeout = Runnable {
        onStatus("识别超时，保留人工接听")
        stop()
    }

    fun start() {
        stop()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            onStatus("麦克风权限未授权")
            return
        }
        if (!config.isConfigured) {
            onStatus("讯飞未配置，保留系统人工接听")
            return
        }

        val token = ++generation
        active = true
        startSegment(token)
        if (!active) return
        recorder = AudioCapture(
            effects = AudioCapture.Effects(
                config.noiseSuppressor, config.echoCanceler, config.autoGain),
            onAudio = { pcm ->
                main.post {
                    if (token == generation && active && !ending) {
                        iat?.let {
                            frames++
                            it.write(pcm)
                        }
                    }
                }
            },
            onError = { message ->
                main.post {
                    if (token == generation && active) {
                        Timber.w("Incoming call capture failed: %s", message.take(80))
                        onStatus("麦克风采集失败，保留人工接听")
                        stop()
                    }
                }
            },
        ).also { it.start() }
        main.postDelayed(listenTimeout, MAX_BEFORE_ANNOUNCEMENT_END_MS)
        onStatus(if (onRejected != null) "讯飞正在监听“接听/拒接”" else "讯飞正在监听“接听”")
    }

    fun onAnnouncementFinished() {
        if (!active || ending) return
        main.removeCallbacks(listenTimeout)
        main.postDelayed(listenTimeout, POST_ANNOUNCEMENT_LISTEN_MS)
    }

    private fun startSegment(token: Int) {
        val currentSegment = ++segment
        frames = 0
        val client = XfIatClient(http, config, object : XfIatClient.Listener {
            override fun onPartial(text: String) = Unit
            override fun onFinal(text: String) {
                main.post {
                    if (token != generation || currentSegment != segment || !active) return@post
                    val action = PhoneAnswerCommand.resolveAction(text)
                    val matched = action == CallVoiceAction.ANSWER ||
                        (action == CallVoiceAction.REJECT && onRejected != null)
                    onRecognized(text, matched)
                    if (action == CallVoiceAction.ANSWER) {
                        onStatus("已识别到接听指令")
                        onAnswered()
                        if (active) stop()
                    } else if (action == CallVoiceAction.REJECT && onRejected != null) {
                        onStatus("已识别到拒接指令")
                        onRejected.invoke()
                        if (active) stop()
                    } else if (ending) {
                        onStatus(if (onRejected != null) "未识别到接听或拒接口令" else "未识别到接听口令")
                        stop()
                    } else {
                        iat = null
                        if (text.isNotBlank()) {
                            onStatus(if (onRejected != null) "未识别到接听或拒接口令，继续监听" else "未识别到接听口令，继续监听")
                            startSegment(token)
                        } else {
                            main.postDelayed({
                                if (token == generation && active && !ending && iat == null) startSegment(token)
                            }, EMPTY_RESULT_RETRY_MS)
                        }
                    }
                }
            }
            override fun onError(message: String) {
                main.post {
                    if (token == generation && currentSegment == segment && active) {
                        Timber.w("Incoming call IAT failed: %s", message.substringBefore('：').take(60))
                        onStatus("讯飞识别失败，保留人工接听")
                        stop()
                    }
                }
            }
        })
        iat = client
        val startError = runCatching { client.start() }.exceptionOrNull()
        if (startError != null) {
            onStatus("讯飞监听启动失败")
            stop()
        }
    }

    private fun finishInput() {
        if (!active || ending) return
        ending = true
        recorder?.stop()
        recorder = null
        val client = iat
        if (frames == 0 || client == null) {
            onStatus("未收到可识别的麦克风数据")
            stop()
            return
        }
        client.endInput()
        main.postDelayed(finalTimeout, FINAL_WAIT_MS)
    }

    fun stop() {
        main.removeCallbacks(listenTimeout)
        main.removeCallbacks(finalTimeout)
        generation++
        active = false
        ending = false
        recorder?.stop()
        recorder = null
        iat?.cancel()
        iat = null
    }

    companion object {
        private const val POST_ANNOUNCEMENT_LISTEN_MS = 8_000L
        private const val MAX_BEFORE_ANNOUNCEMENT_END_MS = 16_000L
        private const val FINAL_WAIT_MS = 4_000L
        private const val EMPTY_RESULT_RETRY_MS = 250L
    }
}
