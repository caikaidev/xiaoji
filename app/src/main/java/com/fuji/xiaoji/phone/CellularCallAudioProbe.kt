package com.fuji.xiaoji.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.fuji.xiaoji.voice.AudioCapture
import com.fuji.xiaoji.voice.VoiceConfig
import com.fuji.xiaoji.voice.XfIatClient
import kotlin.math.sqrt
import okhttp3.OkHttpClient
import timber.log.Timber

/**
 * 来电响铃时的 8 秒短时识别：支持来电自动识别或手动重试。
 * - 自动模式只在最终完整短口令命中时回调接听；
 * - 手动重试只展示数据、不自动接听；本类不调用 Telecom API；
 * - 不读取号码、不存储音频；
 * - 所有状态在主线程维护，录音线程/WS 回调统一切回主线程。
 */
class CellularCallAudioProbe(
    private val context: Context,
    private val onUpdate: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val http by lazy { OkHttpClient() }
    private val config by lazy { VoiceConfig.fromBuild() }
    private var generation = 0
    private var active = false
    private var capture: AudioCapture? = null
    private var client: XfIatClient? = null
    private var frames = 0
    private var nonSilentFrames = 0
    private var peakRms = 0.0
    private var policySilenced: Boolean? = null
    private var latestText = ""
    private var startAt = 0L
    private var waitingFinal = false
    private var autoAnswerCallback: ((String) -> Unit)? = null

    fun start(onConfirmedAnswer: ((String) -> Unit)? = null): String {
        if (Looper.myLooper() != Looper.getMainLooper())
            return "操作必须在主线程执行"
        if (active) return "正在监听，请说“接听”，无需重复启动"
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) return "缺少麦克风权限 RECORD_AUDIO"
        stopInternal()
        val token = ++generation
        active = true
        waitingFinal = false
        autoAnswerCallback = onConfirmedAnswer
        frames = 0
        nonSilentFrames = 0
        peakRms = 0.0
        policySilenced = null
        latestText = ""
        startAt = SystemClock.elapsedRealtime()

        if (config.isConfigured) {
            val iat = XfIatClient(http, config, object : XfIatClient.Listener {
                override fun onPartial(text: String) {
                    main.post {
                        if (token == generation && active) {
                            latestText = text.take(160)
                            emit("讯飞中间结果")
                        }
                    }
                }
                override fun onFinal(text: String) {
                    main.post {
                        if (token != generation || !active) return@post
                        latestText = text.take(160)
                        val onAnswer = autoAnswerCallback?.takeIf { PhoneAnswerCommand.matches(text) }
                        // 先关闭 AudioRecord/IAT 再请求 Telecom，避免接通瞬间的麦克风争用。
                        finish("讯飞最终结果：${text.ifBlank { "（空）" }}", token)
                        if (onAnswer != null) {
                            Timber.i("Cellular ASR complete: exact answer command")
                            onAnswer(text)
                        }
                    }
                }
                override fun onError(message: String) {
                    main.post {
                        if (token == generation && active)
                            finish("讯飞识别异常：$message", token)
                    }
                }
            })
            val failure = runCatching { iat.start() }.exceptionOrNull()
            if (failure == null) {
                client = iat
            } else {
                Timber.w(failure, "Cellular audio probe IAT start failed")
                latestText = "讯飞启动异常：${failure.javaClass.simpleName}"
            }
        } else {
            latestText = "讯飞密钥未配置；仅采集麦克风数据"
        }

        val recording = AudioCapture(
            effects = AudioCapture.Effects(config.noiseSuppressor, config.echoCanceler, config.autoGain),
            onAudio = { pcm ->
                main.post {
                    if (token != generation || !active || waitingFinal) return@post
                    frames++
                    val volume = calculateRms(pcm)
                    peakRms = maxOf(peakRms, volume)
                    if (volume > AUDIBLE_RMS_THRESHOLD) nonSilentFrames++
                    // 复用现有在线听写接口，音频仅发送至讯飞，不保存到本地。
                    client?.write(pcm)
                    if (frames % 10 == 0) emit("正在监听")
                }
            },
            onError = { message ->
                main.post {
                    if (token == generation && active) finish("录音失败：$message", token)
                }
            },
            onSilenced = { silenced ->
                main.post {
                    if (token == generation && active) {
                        policySilenced = silenced
                        emit("系统录音状态更新")
                    }
                }
            },
        )
        capture = recording
        recording.start()
        emit("正在启动 AudioRecord")
        main.postDelayed({
            if (token == generation && active && !waitingFinal) {
                waitingFinal = true
                capture?.stop()
                capture = null
                if (client == null) {
                    finish("仅录音测试结束（讯飞不可用）", token)
                } else {
                    client?.endInput()
                    emit("录音结束，等待讯飞最终结果")
                    main.postDelayed({
                        if (token == generation && active)
                            finish("讯飞结果等待超时（4秒）", token)
                    }, FINAL_TIMEOUT_MS)
                }
            }
        }, PROBE_DURATION_MS)
        return if (onConfirmedAnswer != null)
            "自动监听开启（8秒），直接说“接听”即可接听"
        else "已启动手动诊断（8秒），本次不会语音接听"
    }

    fun stop(reason: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { stop(reason) }
            return
        }
        if (!active) return
        stopInternal()
        emit(reason)
    }

    private fun finish(result: String, token: Int) {
        if (!active || token != generation) return
        val summary = summary(result)
        stopInternal()
        Timber.i("Cellular audio probe finished: %s", summary)
        onUpdate(summary)
    }

    private fun stopInternal() {
        autoAnswerCallback = null
        generation++
        active = false
        waitingFinal = false
        capture?.stop()
        capture = null
        client?.cancel()
        client = null
    }

    private fun emit(stage: String) {
        val message = summary(stage)
        onUpdate(message)
        if (frames == 1 || frames % 20 == 0)
            Timber.i("Cellular audio probe: %s", message.replace('\n', ' '))
    }

    private fun summary(stage: String): String {
        val silenced = when (policySilenced) {
            true -> "是"
            false -> "否"
            null -> "未获取（不代表正常）"
        }
        val age = if (startAt == 0L) 0L else SystemClock.elapsedRealtime() - startAt
        return "$stage（${age}ms）\n" +
            "PCM帧：$frames；非静音帧：$nonSilentFrames；峰值RMS：${"%.4f".format(java.util.Locale.US, peakRms)}\n" +
            "系统静音：$silenced\n" +
            "讯飞文本：${latestText.ifBlank { "（暂无）" }}"
    }

    private fun calculateRms(pcm: ByteArray): Double {
        val count = pcm.size / 2
        if (count <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until count) {
            val lo = pcm[i * 2].toInt() and 0xff
            val hi = pcm[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            sum += sample.toDouble() * sample
        }
        return (sqrt(sum / count) / 32768.0).coerceIn(0.0, 1.0)
    }

    companion object {
        private const val PROBE_DURATION_MS = 8_000L
        private const val FINAL_TIMEOUT_MS = 4_000L
        private const val AUDIBLE_RMS_THRESHOLD = 0.005
    }
}
