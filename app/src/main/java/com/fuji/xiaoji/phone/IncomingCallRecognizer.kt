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
 * 录音和 IAT 只在本轮来电存活；迟到回调按 generation 丢弃。
 */
internal class IncomingCallRecognizer(
    private val context: Context,
    private val onAnswered: () -> Unit,
    private val onRecognized: (String, Boolean) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val config by lazy { VoiceConfig.fromBuild() }
    private val http by lazy { OkHttpClient() }
    private var generation = 0
    private var active = false
    private var ending = false
    private var recorder: AudioCapture? = null
    private var iat: XfIatClient? = null
    private var frames = 0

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
        ending = false
        frames = 0
        val client = XfIatClient(http, config, object : XfIatClient.Listener {
            override fun onPartial(text: String) = Unit
            override fun onFinal(text: String) {
                main.post {
                    if (token != generation || !active) return@post
                    val matched = PhoneAnswerCommand.matches(text)
                    onRecognized(text, matched)
                    onStatus(if (matched) "已识别到接听指令" else "未识别到接听口令")
                    stop()
                    // 必须先释放录音，再交给 Service 校验当前来电并执行系统接听。
                    if (matched) onAnswered()
                }
            }
            override fun onError(message: String) {
                main.post {
                    if (token == generation && active) {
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
            return
        }

        recorder = AudioCapture(
            effects = AudioCapture.Effects(
                config.noiseSuppressor, config.echoCanceler, config.autoGain),
            onAudio = { pcm ->
                main.post {
                    if (token == generation && active && !ending) {
                        frames++
                        client.write(pcm)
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
        onStatus("讯飞正在监听“接听”（8秒）")

        main.postDelayed({
            if (token == generation && active && !ending) {
                ending = true
                recorder?.stop()
                recorder = null
                if (frames == 0) {
                    onStatus("未收到麦克风数据")
                    stop()
                } else {
                    iat?.endInput()
                    main.postDelayed({
                        if (token == generation && active) {
                            onStatus("识别超时，保留人工接听")
                            stop()
                        }
                    }, FINAL_WAIT_MS)
                }
            }
        }, LISTEN_MS)
    }

    fun stop() {
        generation++
        active = false
        ending = false
        recorder?.stop()
        recorder = null
        iat?.cancel()
        iat = null
    }

    companion object {
        private const val LISTEN_MS = 8_000L
        private const val FINAL_WAIT_MS = 4_000L
    }
}
