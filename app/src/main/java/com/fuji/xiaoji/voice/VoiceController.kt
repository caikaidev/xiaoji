package com.fuji.xiaoji.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.fuji.xiaoji.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import com.fuji.xiaoji.voice.VoiceStateMachine.Action
import com.fuji.xiaoji.voice.VoiceStateMachine.Event

/**
 * 语音主流程：录音 → 唤醒 → 拉起 App 并提示音 → 听一句命令词 → 展示结果 → 回到等待唤醒。
 *
 * 由常驻服务调用 [start] / [stop]；所有状态在单独的 voice 线程中变更，UI 通过 [state] 观察。
 */
object VoiceController {

    enum class Status {
        IDLE, NOT_CONFIGURED, NO_PERMISSION, NO_MIC_ACCESS, PREPARING, WAITING_WAKE, LISTENING, ERROR
    }

    data class UiState(
        val status: Status = Status.IDLE,
        val lastText: String? = null,
        val lastCommand: VoiceCommand? = null,
        val error: String? = null,
    )

    /** 当前讯飞配置摘要（密钥打码），首页调试区展示。 */
    val debugInfo: String get() = config.debugSummary()

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val handler: Handler by lazy {
        Handler(HandlerThread("xiaoji-voice").apply { start() }.looper)
    }

    private val config = VoiceConfig.fromBuild()
    private val machine = VoiceStateMachine()
    private val phrases = VoiceCommands.phrases()

    private lateinit var appContext: Context
    private var engine: AikitEngine? = null
    private var audio: AudioCapture? = null
    /** 是否应处于运行中（start 之后、stop 之前）。 */
    private var active = false
    private var starting = false
    private var dataLoaded = false
    /** 唤醒提示音期间不把录音送去识别，避免把提示音当成指令。 */
    private var muteUntil = 0L

    /**
     * 启动语音（幂等）。[micAllowed] 为 false 表示前台服务没有拿到麦克风类型（Android 14+ 后台拉起），
     * 此时录音会被系统静音，需要用户打开一次 App。
     */
    fun start(context: Context, micAllowed: Boolean) {
        appContext = context.applicationContext
        handler.post { doStart(micAllowed) }
    }

    fun stop() {
        handler.post {
            active = false
            execute(machine.handle(Event.Stop))
            audio?.stop()
            audio = null
            handler.removeCallbacksAndMessages(null)
            _state.update { it.copy(status = Status.IDLE) }
        }
    }

    private fun doStart(micAllowed: Boolean) {
        if (!config.isConfigured) {
            Timber.w("iFlytek credentials not configured, voice disabled")
            setStatus(Status.NOT_CONFIGURED)
            return
        }
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            setStatus(Status.NO_PERMISSION)
            return
        }
        if (!micAllowed) {
            setStatus(Status.NO_MIC_ACCESS)
            return
        }
        active = true
        if (starting || machine.state != VoiceStateMachine.State.Stopped) {
            // 已在运行：从后台恢复到可录音时重新打开麦克风
            ensureAudio()
            return
        }
        starting = true
        setStatus(Status.PREPARING)
        Timber.i("Voice config:\n%s", config.debugSummary())
        try {
            val workDir = AikitResources.prepare(appContext, config.keyword, config.wakeThreshold, phrases)
            val engine = engine ?: AikitEngine(config, engineCallback).also { engine = it }
            engine.init(appContext, workDir)
        } catch (t: Throwable) {
            Timber.e(t, "Voice prepare failed")
            starting = false
            reportError("语音初始化失败：${t.message}")
        }
    }

    private val engineCallback = object : AikitEngine.Callback {
        override fun onAuth(code: Int) {
            handler.post { onAuthResult(code) }
        }

        override fun onWake(raw: String) {
            handler.post { dispatch(Event.Wake) }
        }

        override fun onCommand(text: String) {
            handler.post {
                val session = currentSession() ?: return@post
                dispatch(Event.Recognized(session, text))
            }
        }

        override fun onCommandEnd() {
            handler.post {
                val session = currentSession() ?: return@post
                // 结束事件可能先于最终结果到达，稍等一下再判定为无结果
                handler.postDelayed({ dispatch(Event.NoResult(session)) }, RESULT_GRACE_MS)
            }
        }

        override fun onEngineError(ability: String, code: Int, message: String) {
            handler.post { dispatch(Event.Error("${describe(code)}（$code）$message")) }
        }
    }

    private fun onAuthResult(code: Int) {
        starting = false
        if (code != 0) {
            reportError("讯飞授权失败（$code）：${describe(code)}")
            return
        }
        if (!active) return
        if (!dataLoaded) {
            val error = engine?.loadData(AikitResources.keywordFile(appContext), AikitResources.fsaFile(appContext))
            if (error != null) {
                reportError(error)
                return
            }
            dataLoaded = true
        }
        ensureAudio()
        dispatch(Event.Ready)
    }

    private fun ensureAudio() {
        if (audio?.isRunning == true) return
        audio = AudioCapture(
            effects = AudioCapture.Effects(config.noiseSuppressor, config.echoCanceler, config.autoGain),
            onAudio = { pcm -> handler.post { onAudio(pcm) } },
            onError = { message -> handler.post { dispatch(Event.Error(message)) } },
        ).also { it.start() }
    }

    private fun onAudio(pcm: ByteArray) {
        if (!active || SystemClock.elapsedRealtime() < muteUntil) return
        val engine = engine ?: return
        if (!engine.isWaking && !engine.isListening) return
        engine.write(pcm)?.let { dispatch(Event.Error(it)) }
    }

    private fun dispatch(event: Event) {
        Timber.d("Voice event %s in %s", event, machine.state)
        execute(machine.handle(event))
    }

    private fun execute(actions: List<Action>) {
        val engine = engine
        for (action in actions) {
            when (action) {
                Action.StartWake -> {
                    val error = engine?.startWake()
                    if (error != null) {
                        dispatch(Event.Error(error))
                        return
                    }
                    setStatus(Status.WAITING_WAKE)
                }
                Action.StopWake -> engine?.stopWake()
                is Action.StartListen -> {
                    val error = engine?.startListen()
                    if (error != null) {
                        dispatch(Event.Error(error))
                        return
                    }
                    setStatus(Status.LISTENING)
                    handler.postDelayed({ dispatch(Event.Timeout(action.session)) }, action.timeoutMs)
                }
                Action.StopListen -> engine?.stopListen()
                Action.WakeFeedback -> wakeFeedback()
                is Action.Deliver -> deliver(action.text)
                is Action.ReportError -> reportError(action.message)
            }
        }
    }

    private fun wakeFeedback() {
        Timber.i("Wake up!")
        muteUntil = SystemClock.elapsedRealtime() + MUTE_AFTER_WAKE_MS
        runCatching {
            ToneGenerator(AudioManager.STREAM_MUSIC, 80).apply {
                startTone(ToneGenerator.TONE_PROP_BEEP, 150)
                handler.postDelayed({ release() }, 300)
            }
        }.onFailure { Timber.w(it, "Beep failed") }
        // 拉起主界面；后台启动需要"后台弹出页面 / 悬浮窗"权限，已在权限引导中申请
        runCatching {
            appContext.startActivity(
                Intent(appContext, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            )
        }.onFailure { Timber.w(it, "Bring app to front failed") }
    }

    private fun deliver(text: String) {
        val command = VoiceCommands.match(text)
        Timber.i("Voice command: text=%s matched=%s", text, command)
        _state.update { it.copy(lastText = text, lastCommand = command, error = null) }
    }

    private fun reportError(message: String) {
        Timber.e("Voice error: %s", message)
        _state.update { it.copy(status = Status.ERROR, error = message) }
        // 运行中出错：稍后自动恢复到等待唤醒（授权 / 初始化失败则等下次 start 重试）
        if (active && dataLoaded) {
            handler.postDelayed({ if (active) { ensureAudio(); dispatch(Event.Ready) } }, RECOVER_DELAY_MS)
        }
    }

    private fun setStatus(status: Status) {
        _state.update { it.copy(status = status, error = if (status == Status.ERROR) it.error else null) }
    }

    private fun currentSession(): Int? = (machine.state as? VoiceStateMachine.State.Listening)?.session

    /** 常见错误码说明，摘自讯飞 AIKit 文档的错误码表。 */
    private fun describe(code: Int): String = when (code) {
        18005, 18707 -> "授权已过期"
        18006 -> "设备时间不准"
        18007 -> "授权应用不匹配（APIKey / APISecret）"
        18105 -> "资源加载失败，workDir 内未找到对应资源"
        18301 -> "SDK 未初始化"
        18310 -> "会话重复开启"
        18601 -> "协议中未找到该能力 ID"
        18700 -> "能力未授权"
        18701 -> "网络不通"
        18704 -> "应用未注册（AppID 不存在或未授权该 SDK）"
        18705 -> "APIKey / APISecret 校验失败"
        18708 -> "无可用授权（授权量已满或不支持该架构）"
        18709 -> "未找到该 AppID 绑定的能力"
        18714 -> "应用信息错误（AppID / APIKey / APISecret）"
        else -> "未知错误"
    }

    private const val RESULT_GRACE_MS = 300L
    private const val MUTE_AFTER_WAKE_MS = 300L
    private const val RECOVER_DELAY_MS = 3_000L
}
