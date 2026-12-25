package com.fuji.xiaoji.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.diagnostics.VoiceDiagnostics
import com.fuji.xiaoji.diagnostics.VoiceTraceJournal.Stage
import com.fuji.xiaoji.voice.VoiceStateMachine.Action
import com.fuji.xiaoji.voice.VoiceStateMachine.Event
import com.fuji.xiaoji.voice.ui.VoicePanelPresenter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import timber.log.Timber

/**
 * 语音主流程，跑在常驻服务里：
 * 录音 → 离线匹配配置的唤醒词 → 弹出浮层并回应"在呢" → 讯飞在线听写 → 浮层显示文字、交给 [queryHandler] → 回到等待唤醒。
 *
 * 由常驻服务调用 [start] / [stop]；所有状态在单独的 voice 线程中变更，首页通过 [state]、浮层通过 [panel] 观察。
 */
object VoiceController {

    private val playbackGate = PlaybackGate()
    private val playbackSequence = java.util.concurrent.atomic.AtomicLong()
    private var resumeAfterPlayback: Int? = null

    /** 播报等待当前听写结束；占用期间不向唤醒或听写引擎送音频，结束后恢复。 */
    internal suspend fun withServerPlayback(block: suspend () -> Unit) {
        val token = playbackSequence.incrementAndGet()
        try {
            kotlinx.coroutines.withTimeout(20_000) {
                while (true) {
                    val acquired = kotlinx.coroutines.CompletableDeferred<Boolean>()
                    playbackHandler.post {
                        if (!acquired.isActive) return@post
                        val ok = playbackGate.acquire(token, machine.state)
                        if (ok) engine?.stopWake()
                        acquired.complete(ok)
                    }
                    val ok = try { acquired.await() } finally { acquired.cancel() }
                    if (ok) break
                    kotlinx.coroutines.delay(50)
                }
            }
            block()
        } finally {
            playbackHandler.post {
                if (playbackGate.release(token)) {
                    val session = resumeAfterPlayback
                    resumeAfterPlayback = null
                    if (session != null) dispatch(Event.ResumeListen(session))
                    if (active && machine.state == VoiceStateMachine.State.WaitingWake) startWake(0)
                }
            }
        }
    }

    enum class Status {
        IDLE, NOT_CONFIGURED, NO_PERMISSION, NO_MIC_ACCESS, PREPARING, WAITING_WAKE, ERROR
    }

    /** 最近一次唤醒：[atMillis] 为系统时间，[score] 为讯飞返回的得分（用来调门限）。 */
    data class WakeInfo(val atMillis: Long, val keyword: String?, val score: Int?, val count: Int)

    data class UiState(
        val status: Status = Status.IDLE,
        /** 本次录音已收到首帧；与唤醒会话状态一起用于展示就绪。 */
        val audioReady: Boolean = false,
        /** 最近成功启动唤醒会话的门限，未就绪时为空。 */
        val appliedWakeThreshold: Int? = null,
        val lastWake: WakeInfo? = null,
        /** 最近一次识别出的文字。 */
        val lastQuery: String? = null,
        /** 最近一次的回复（大模型解析后的提示语）。 */
        val lastAnswer: String? = null,
        val error: String? = null,
    )

    /** 浮层状态；为 null 时浮层关闭。 */
    data class PanelState(
        val session: Int,
        val phase: Phase,
        val text: String = "",
        val error: String? = null,
        /** 识别结果已交给 [queryHandler]，还在等回复。 */
        val pending: Boolean = false,
        /** [queryHandler] 的回复，显示在标题。 */
        val answer: String? = null,
        val manual: Boolean = false,
    ) {
        enum class Phase { REPLYING, LISTENING, DONE }
    }

    /** 当前讯飞配置摘要（密钥打码），诊断页展示。 */
    val debugInfo: String get() = config.debugSummary() + "\n实际唤醒门限：" + (_state.value.appliedWakeThreshold ?: "未生效")

    /** 用户提示与运行时词表使用同一配置。 */
    val keywordLabel: String get() = config.keywordLabel

    /** 识别结果的去处，由 [com.fuji.xiaoji.XiaojiApp] 设置为大模型助手。 */
    @Volatile var queryHandler: VoiceQueryHandler = VoiceQueryHandler.LOG_ONLY

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _panel = MutableStateFlow<PanelState?>(null)
    val panel: StateFlow<PanelState?> = _panel.asStateFlow()

    /** 麦克风音量（0–1），浮层动画用。 */
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())

    private val handler: Handler by lazy {
        Handler(HandlerThread("xiaoji-voice").apply { start() }.looper)
    }
    // 强制升级会停止唤醒和听写，清理语音回调时仍要保留播放权请求。
    private val playbackHandler: Handler by lazy { Handler(handler.looper) }

    private val config = VoiceConfig.fromBuild()
    private val machine = VoiceStateMachine()
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private lateinit var appContext: Context
    private var engine: AikitEngine? = null
    private var audio: AudioCapture? = null
    private var reply: ReplyPlayer? = null
    private var presenter: VoicePanelPresenter? = null

    @androidx.annotation.MainThread
    internal fun launchExternalApp(packageName: String, launch: () -> Unit) {
        val current = presenter
        if (current == null) launch() else current.launchExternalApp(packageName, launch)
    }

    private var iat: XfIatClient? = null
    // 每句听写有独立代次，防止上一句迟到的超时/回调污染手动模式的下一句。
    @Volatile private var listenGeneration = 0
    private var manualSession = false
    private var skipNextReply = false
    private var manualTimeout: Runnable? = null
    /** 来电状态只负责暂停/恢复原语音录音；本机接听语音交互由 Service 独立持有。 */
    private var cellularCallState = TelephonyManager.CALL_STATE_IDLE
    /** 是否应处于运行中（start 之后、stop 之前）。 */
    private var active = false
    private var starting = false
    private var dataLoaded = false
    // 词表所用门限；切换失败时置空，禁止用旧词表开启新会话。
    private var loadedWakeThreshold: Int? = null
    private var wakeCount = 0
    private var diagnosticStart = 0
    private var wakeDiagnosticSession: Int? = null

    /** 只写日志：等待唤醒属于启动批次，听写 / 回应属于对应轮次。 */
    private fun diagnosticSession(): Int? = when (val current = machine.state) {
        is VoiceStateMachine.State.Replying -> current.session
        is VoiceStateMachine.State.Listening -> current.session
        is VoiceStateMachine.State.Holding -> current.session
        else -> null
    }

    private fun diagnostic(stage: Stage, event: String, session: Int? = diagnosticSession(), code: Int? = null) {
        val journal = VoiceDiagnostics.journal
        journal.record(session?.let(journal::session) ?: journal.startup(diagnosticStart), stage, event, code)
    }

    /**
     * 启动语音（幂等）。[micAllowed] 为 false 表示前台服务没有拿到麦克风类型（Android 14+ 后台拉起），
     * 此时录音会被系统静音，需要用户打开一次 App。
     */
    fun start(context: Context, micAllowed: Boolean) {
        appContext = context.applicationContext
        if (presenter == null) presenter = VoicePanelPresenter(appContext, panel, level, ::cancelPanel)
        handler.post { doStart(micAllowed) }
    }

    /** 持久化选择；正在交互、播放或通话时由下一次 startWake 安全应用。 */
    fun selectWakeSensitivity(context: Context, value: WakeSensitivity) {
        val old = WakeSensitivitySettings.selected(context)
        if (old == value) return
        WakeSensitivitySettings.save(context, value)
        handler.post {
            Timber.i("Wake sensitivity requested: from=%d to=%d applied=%s state=%s playback=%s call=%d",
                old.threshold, value.threshold, _state.value.appliedWakeThreshold, machine.state, playbackGate.busy, cellularCallState)
            if (active && machine.state == VoiceStateMachine.State.WaitingWake) startWake(0)
        }
    }

    fun stop() {
        // 立即使迟到回复失效，并撤回已排队到主线程的业务动作。
        _panel.value = null
        mainHandler.removeCallbacksAndMessages(null)
        handler.post {
            queryHandler.cancelAccepted()
            diagnostic(Stage.SESSION, "service_stop")
            active = false
            cellularCallState = TelephonyManager.CALL_STATE_IDLE
            skipNextReply = false
            playbackGate.clear()
            resumeAfterPlayback = null
            execute(machine.handle(Event.Stop))
            audio?.stop()
            audio = null
            handler.removeCallbacksAndMessages(null)
            _state.update { it.copy(status = Status.IDLE, audioReady = false, appliedWakeThreshold = null) }
        }
    }

    /** 手动唤醒保持会话，直到用户停止或达到整轮超时。 */
    fun wakeManually(onStarted: () -> Unit = {}, onRejected: (String) -> Unit) {
        wakeProgrammatically(
            manual = true,
            skipReply = false,
            diagnosticEvent = "manual",
            onStarted = onStarted,
            onRejected = onRejected,
        )
    }

    /**
     * TTS 播报携带 listen=true 时，播报结束后等效手动唤起讯飞听写：
     * 跳过“在的”回应语直接开始单轮听写，未说话自动收起浮层。
     */
    fun wakeFromTtsListen(onStarted: () -> Unit = {}, onRejected: (String) -> Unit = {}) {
        wakeProgrammatically(
            manual = false,
            skipReply = true,
            diagnosticEvent = "tts_listen",
            onStarted = onStarted,
            onRejected = onRejected,
        )
    }

    private fun wakeProgrammatically(
        manual: Boolean,
        skipReply: Boolean,
        diagnosticEvent: String,
        onStarted: () -> Unit,
        onRejected: (String) -> Unit,
    ) {
        handler.post {
            val state = _state.value
            val reason = when {
                playbackGate.busy -> "正在播报，请播报结束后再说话"
                !::appContext.isInitialized -> "语音服务尚未启动，请稍后重试"
                !StartupPermissions.ready(appContext) -> "请先完成必需权限授权"
                _panel.value != null || machine.state is VoiceStateMachine.State.Replying ||
                    machine.state is VoiceStateMachine.State.Listening -> "当前语音会话尚未结束"
                !config.isConfigured -> "尚未配置讯飞密钥，请检查诊断页"
                !active || !dataLoaded || state.status != Status.WAITING_WAKE ||
                    machine.state != VoiceStateMachine.State.WaitingWake ->
                    "语音服务尚未就绪，请稍后重试或查看诊断页"
                !state.audioReady -> "麦克风尚未就绪，请稍后重试"
                else -> null
            }
            if (reason != null) {
                mainHandler.post { onRejected(reason) }
                return@post
            }
            // 不伪造唤醒词命中或得分；串行派发也可避免连续点击创建重复会话。
            manualSession = manual
            skipNextReply = skipReply
            dispatch(Event.Wake)
            diagnostic(Stage.WAKE, diagnosticEvent)
            onStarted()
        }
    }

    /**
     * RINGING 时先释放小集原有 AudioRecord，随后允许来电专用 ASR 启动。
     * 通话期间不再启动普通唤醒；IDLE 后恢复原来的录音和 KWS。
     */
    fun onCellularCallStateChanged(newState: Int, onRingingAudioReleased: () -> Unit = {}) {
        handler.post {
            if (cellularCallState == newState) return@post
            cellularCallState = newState
            Timber.i("Cellular voice state=%s", newState)
            when (newState) {
                TelephonyManager.CALL_STATE_RINGING, TelephonyManager.CALL_STATE_OFFHOOK -> {
                    if (machine.state is VoiceStateMachine.State.Replying ||
                        machine.state is VoiceStateMachine.State.Listening ||
                        machine.state is VoiceStateMachine.State.Holding) {
                        queryHandler.cancelAccepted()
                        dispatch(Event.Cancel)
                    }
                    engine?.stopWake()
                    audio?.stop()
                    audio = null
                    _state.update { it.copy(audioReady = false) }
                    if (newState == TelephonyManager.CALL_STATE_RINGING)
                        mainHandler.post { onRingingAudioReleased() }
                }
                TelephonyManager.CALL_STATE_IDLE -> {
                    if (active && dataLoaded) {
                        ensureAudio()
                        if (machine.state == VoiceStateMachine.State.WaitingWake) startWake(0)
                    }
                }
            }
        }
    }

    /** 服务端录音控制串行进入语音线程；结束会提交最终听写，取消不会提交。 */
    suspend fun controlRecording(status: String): String {
        val result = kotlinx.coroutines.CompletableDeferred<String>()
        handler.post {
            if (!result.isActive) return@post
            try {
                when (status) {
                    "0" -> wakeManually(
                        onStarted = { result.complete("语音会话已开启") },
                        onRejected = { result.completeExceptionally(IllegalStateException(it)) },
                    )
                    "1" -> {
                        val current = machine.state as? VoiceStateMachine.State.Listening
                            ?: error("当前没有正在进行的听写")
                        dispatch(Event.ListenTimeout(current.session))
                        result.complete("听写输入已结束，等待最终识别")
                    }
                    "2" -> {
                        queryHandler.cancelAccepted()
                        dispatch(Event.Cancel)
                        result.complete("语音会话已取消")
                    }
                    else -> error("录音状态无效")
                }
            } catch (e: Exception) { result.completeExceptionally(e) }
        }
        return try { kotlinx.coroutines.withTimeout(5_000) { result.await() } }
        finally { result.cancel() }
    }

    /** 用户关闭浮层。 */
    fun cancelPanel() {
        handler.post {
            queryHandler.cancelAccepted()
            diagnostic(Stage.SESSION, "user_cancel", _panel.value?.session)
            dispatch(Event.Cancel)
        }
    }

    private fun doStart(micAllowed: Boolean) {
        if (!config.isConfigured) {
            diagnostic(Stage.INIT, "missing_config")
            Timber.w("iFlytek credentials not configured, voice disabled")
            setStatus(Status.NOT_CONFIGURED)
            return
        }
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            diagnostic(Stage.RECORDING, "permission_missing")
            setStatus(Status.NO_PERMISSION)
            return
        }
        if (!micAllowed) {
            diagnostic(Stage.RECORDING, "foreground_mic_unavailable")
            setStatus(Status.NO_MIC_ACCESS)
            return
        }
        active = true
        if (starting || machine.state != VoiceStateMachine.State.Stopped) {
            // 已在运行：从后台恢复到可录音时重新打开麦克风
            ensureAudio()
            return
        }
        wakeDiagnosticSession = null
        diagnosticStart++
        diagnostic(Stage.INIT, "begin")
        starting = true
        setStatus(Status.PREPARING)
        Timber.i("Voice config:\n%s", config.debugSummary())
        try {
            // 已经加载过资源时保留原门限，等待 startWake 在安全时机统一切换。
            val threshold = loadedWakeThreshold ?: WakeSensitivitySettings.selected(appContext).threshold
            val workDir = if (dataLoaded) AikitResources.workDir(appContext)
                else AikitResources.prepare(appContext, config.keyword, threshold).also { loadedWakeThreshold = threshold }
            Timber.i("Wake sensitivity startup: requested=%d resources=%s", WakeSensitivitySettings.selected(appContext).threshold, loadedWakeThreshold)
            if (reply == null) reply = ReplyPlayer(appContext, XfTtsClient(http, config), config.ttsVoice)
            val engine = engine ?: AikitEngine(config, engineCallback).also { engine = it }
            diagnostic(Stage.AUTH, "begin")
            engine.init(appContext, workDir)
        } catch (t: Throwable) {
            diagnostic(Stage.INIT, "failure")
            Timber.e(t, "Voice prepare failed")
            starting = false
            reportError("语音初始化失败：${t.message}")
        }
    }

    private val engineCallback = object : AikitEngine.Callback {
        override fun onAuth(code: Int) {
            handler.post { onAuthResult(code) }
        }

        override fun onWake(result: WakeText.WakeResult) {
            handler.post {
                val applied = _state.value.appliedWakeThreshold
                val musicActive = runCatching {
                    appContext.getSystemService(android.media.AudioManager::class.java)?.isMusicActive
                }.getOrNull()
                Timber.i("Wake candidate: keyword=%s score=%s sdkThreshold=%s requested=%s applied=%s state=%s playback=%s musicActive=%s call=%d",
                    result.keyword, result.score, result.threshold, WakeSensitivitySettings.selected(appContext).threshold,
                    applied, machine.state, playbackGate.busy, musicActive, cellularCallState)
                if (machine.state != VoiceStateMachine.State.WaitingWake || _panel.value != null ||
                    playbackGate.busy || cellularCallState != TelephonyManager.CALL_STATE_IDLE ||
                    engine?.isWaking != true || applied == null) {
                    Timber.i("Wake candidate ignored: not listening")
                    return@post
                }
                if (result.threshold != null && result.threshold != applied) {
                    Timber.w("Wake candidate ignored: SDK threshold mismatch sdk=%d applied=%d", result.threshold, applied)
                    diagnostic(Stage.WAKE, "threshold_mismatch")
                    return@post
                }
                if (!result.meetsThreshold(applied)) {
                    Timber.w("Wake candidate ignored: missing keyword/score or below threshold")
                    diagnostic(Stage.WAKE, "invalid_or_below_threshold")
                    return@post
                }
                if (!WakeText.matchesKeyword(result, config.keyword)) {
                    // IVW_KEYWORD_1 已换成讯飞提供的去掉 Demo 唤醒词"你好小迪"的版本，正常不会再出现；
                    // 万一命中别的词也不算唤醒，只记诊断，继续等待
                    Timber.w("Ignore wake by unexpected keyword %s (expect %s)", result.keyword, config.keyword)
                    diagnostic(Stage.WAKE, "unexpected_keyword")
                    return@post
                }
                wakeCount++
                _state.update {
                    it.copy(lastWake = WakeInfo(System.currentTimeMillis(), result.keyword, result.score, wakeCount))
                }
                manualSession = false
                dispatch(Event.Wake)
                diagnostic(Stage.WAKE, "matched")
                Timber.i("Wake accepted: keyword=%s score=%s threshold=%d session=%s", result.keyword, result.score, applied, wakeDiagnosticSession)
            }
        }

        override fun onEngineError(code: Int, message: String) {
            handler.post {
                diagnostic(Stage.WAKE, "engine_failure", code = code)
                dispatch(Event.Error("${describe(code)}（$code）$message"))
            }
        }
    }

    private fun onAuthResult(code: Int) {
        starting = false
        diagnostic(Stage.AUTH, if (code == 0) "success" else "failure", code = code)
        if (code != 0) {
            reportError("讯飞授权失败（$code）：${describe(code)}")
            return
        }
        if (!active) return
        if (!dataLoaded) {
            val error = engine?.loadKeyword(AikitResources.keywordFile(appContext))
            if (error != null) {
                diagnostic(Stage.RESOURCE, "failure", code = VoiceDiagnostics.errorCode(error))
                reportError(error)
                return
            }
            diagnostic(Stage.RESOURCE, "loaded")
            dataLoaded = true
            if (config.replyText.isNotBlank()) reply?.prefetch(config.replyText)
        }
        ensureAudio()
        dispatch(Event.Ready)
    }

    private fun ensureAudio() {
        // SDK 授权/自动恢复回调也不能在来电正在响铃时抢开原 KWS 录音。
        if (cellularCallState != TelephonyManager.CALL_STATE_IDLE) return
        if (audio?.isRunning == true) return
        _state.update { it.copy(audioReady = false) }
        diagnostic(Stage.RECORDING, "start_requested")
        var firstFrame = true
        audio = AudioCapture(
            effects = AudioCapture.Effects(config.noiseSuppressor, config.echoCanceler, config.autoGain),
            onAudio = { pcm -> handler.post {
                if (firstFrame) {
                    diagnostic(Stage.RECORDING, "first_frame")
                    firstFrame = false
                    _state.update { it.copy(audioReady = true) }
                }
                onAudio(pcm)
            } },
            onError = { message -> handler.post {
                _state.update { it.copy(audioReady = false) }
                diagnostic(Stage.RECORDING, "failure", code = VoiceDiagnostics.errorCode(message))
                dispatch(Event.Error(message))
            } },
        ).also { it.start() }
    }

    /** 同一路录音按状态分发：等待唤醒时送唤醒引擎，听写时送讯飞听写，回应与等待处理期间丢弃。 */
    private fun onAudio(pcm: ByteArray) {
        if (!active || playbackGate.busy) return
        if (cellularCallState != TelephonyManager.CALL_STATE_IDLE) return
        when (machine.state) {
            VoiceStateMachine.State.WaitingWake -> {
                val engine = engine ?: return
                if (engine.isWaking) engine.write(pcm)?.let {
                    diagnostic(Stage.WAKE, "write_failure", code = VoiceDiagnostics.errorCode(it))
                    dispatch(Event.Error(it))
                }
            }
            is VoiceStateMachine.State.Listening -> {
                _level.value = rms(pcm)
                iat?.write(pcm)
            }
            else -> Unit
        }
    }

    private fun dispatch(event: Event) {
        if (playbackGate.busy) {
            if (event is Event.ResumeListen) { resumeAfterPlayback = event.session; return }
            if (event == Event.Wake) return
        }
        // 听写事件显式携带原始 session；过期超时 / 回调单独标记，避免误判成当前轮失败。
        when (event) {
            is Event.ListenError -> diagnostic(Stage.IAT,
                if (machine.state == VoiceStateMachine.State.Listening(event.session)) "failure" else "stale_error",
                event.session, VoiceDiagnostics.errorCode(event.message))
            is Event.ListenTimeout -> diagnostic(Stage.IAT,
                if (machine.state == VoiceStateMachine.State.Listening(event.session)) "timeout" else "stale_timeout",
                event.session)
            is Event.Final -> diagnostic(Stage.IAT,
                if (machine.state != VoiceStateMachine.State.Listening(event.session)) "stale_final"
                else if (event.text.isBlank()) "empty_result" else "final_result", event.session)
            else -> Unit
        }
        Timber.d("Voice event %s in %s", event, machine.state)
        execute(machine.handle(event, LISTEN_TIMEOUT_MS))
    }

    private fun execute(actions: List<Action>) {
        val engine = engine
        for (action in actions) {
            when (action) {
                Action.StartWake -> startWake(0)
                Action.StopWake -> engine?.stopWake()
                is Action.ShowPanel -> showPanel(action.session)
                is Action.PlayReply -> playReply(action.session)
                is Action.StartListen -> startListen(action.session, action.timeoutMs)
                is Action.ShowPartial -> _panel.update { it?.copy(text = action.text) }
                Action.EndListenInput -> endListenInput()
                Action.StopListen -> stopListen()
                is Action.Finish -> finishRound(action.text, action.error)
                Action.ClosePanel -> {
                    manualTimeout?.let(handler::removeCallbacks)
                    manualTimeout = null
                    manualSession = false
                    skipNextReply = false
                    queryHandler.cancelPending()
                    _panel.value = null
                }
                is Action.ReportError -> reportError(action.message)
            }
        }
    }

    /**
     * 启动唤醒会话。上一轮刚结束（尤其是刚拉起别的 App）时 SDK 偶尔还没释放会话，start 会失败（如 10005），
     * 所以先静默重试几次，再重置唤醒引擎，都不行才报错（报错后仍会自动恢复）。
     */
    private fun startWake(attempt: Int) {
        if (playbackGate.busy) return
        val engine = engine ?: return
        if (!active || machine.state != VoiceStateMachine.State.WaitingWake ||
            cellularCallState != TelephonyManager.CALL_STATE_IDLE) return
        val selected = WakeSensitivitySettings.selected(appContext).threshold
        if (engine.isWaking && loadedWakeThreshold == selected && _state.value.appliedWakeThreshold == selected) return
        diagnostic(Stage.WAKE_START, if (attempt == 0) "begin" else "retry", wakeDiagnosticSession)
        val error = if (loadedWakeThreshold != selected) {
            val previous = loadedWakeThreshold
            loadedWakeThreshold = null
            _state.update { it.copy(status = Status.PREPARING, appliedWakeThreshold = null) }
            Timber.i("Wake sensitivity applying: from=%s to=%d attempt=%d", previous, selected, attempt)
            val resetError = engine.resetWake(AikitResources.keywordFile(appContext)) {
                AikitResources.prepare(appContext, config.keyword, selected)
            }
            if (resetError == null) {
                loadedWakeThreshold = selected
                engine.startWake(selected)
            } else resetError
        } else {
            val resetError = if (attempt == START_RETRY_DELAYS_MS.size) {
                diagnostic(Stage.WAKE_START, "reset_engine", wakeDiagnosticSession)
                engine.resetWake(AikitResources.keywordFile(appContext))?.also {
                    diagnostic(Stage.WAKE_START, "reset_failure", wakeDiagnosticSession, code = VoiceDiagnostics.errorCode(it))
                    Timber.w("Reset wake failed: %s", it)
                }
            } else null
            resetError ?: engine.startWake(selected)
        }
        if (error == null) {
            diagnostic(Stage.WAKE_START, "success", wakeDiagnosticSession)
            if (attempt > 0) Timber.i("Wake session started after %d retries", attempt)
            if (_state.value.appliedWakeThreshold != selected) {
                Timber.i("Wake sensitivity applied: threshold=%d keywords=%s", selected, config.keywordLabel)
            }
            _state.update { it.copy(appliedWakeThreshold = selected) }
            setStatus(Status.WAITING_WAKE)
            return
        }
        _state.update { it.copy(appliedWakeThreshold = null) }
        Timber.w("Wake start failed: requested=%d loaded=%s attempt=%d error=%s", selected, loadedWakeThreshold, attempt, error)
        diagnostic(Stage.WAKE_START, "failure", wakeDiagnosticSession, code = VoiceDiagnostics.errorCode(error))
        if (attempt < START_RETRY_DELAYS_MS.size) {
            handler.postDelayed({ startWake(attempt + 1) }, START_RETRY_DELAYS_MS[attempt])
        } else {
            dispatch(Event.Error(error))
        }
    }

    private fun showPanel(session: Int) {
        queryHandler.cancelPending()
        wakeDiagnosticSession = session
        diagnostic(Stage.SESSION, "begin", session)
        Timber.i("Wake up! session=%d", session)
        // 语音和按钮唤醒共用此入口，提前恢复连接，与回应播报、听写并行。
        runCatching { queryHandler.onWake() }.onFailure {
            diagnostic(Stage.ASSISTANT, "wake_prepare_failed", session)
        }
        _panel.value = PanelState(
            session,
            PanelState.Phase.REPLYING,
            if (skipNextReply) "" else config.replyText,
            manual = manualSession,
        )
        if (manualSession) {
            val timeoutMs = ManualVoiceSettings.timeoutMs(appContext)
            manualTimeout = Runnable {
                if (_panel.value?.session == session && manualSession) {
                    diagnostic(Stage.SESSION, "manual_timeout", session)
                    dispatch(Event.Cancel)
                }
            }.also { handler.postDelayed(it, timeoutMs) }
        }
        WakeHaptics.play(appContext)
        presenter?.show(session)
    }

    private fun playReply(session: Int) {
        val skip = skipNextReply
        skipNextReply = false
        val player = reply
        // 回应语为空或由 TTS listen 触发直接听写时，只显示动画并直接开始听写
        if (skip || player == null || config.replyText.isBlank()) {
            dispatch(Event.ReplyDone(session))
            return
        }
        player.play(config.replyText) { handler.post { dispatch(Event.ReplyDone(session)) } }
    }

    private fun startListen(session: Int, timeoutMs: Long) {
        val generation = ++listenGeneration
        diagnostic(Stage.IAT, "begin", session)
        _panel.update { it?.copy(phase = PanelState.Phase.LISTENING, text = "", error = null, pending = false, answer = null) }
        iat = XfIatClient(http, config, object : XfIatClient.Listener {
            override fun onPartial(text: String) {
                handler.post { if (listenGeneration == generation) dispatch(Event.Partial(session, text)) }
            }

            override fun onFinal(text: String) {
                handler.post { if (listenGeneration == generation) dispatch(Event.Final(session, text)) }
            }

            override fun onError(message: String) {
                handler.post { if (listenGeneration == generation) dispatch(Event.ListenError(session, message)) }
            }
        }).also { it.start() }
        handler.postDelayed({ if (listenGeneration == generation) dispatch(Event.ListenTimeout(session)) }, timeoutMs)
        // 一直没开口就提前结束，不必等满最长时长
        handler.postDelayed({
            val panel = _panel.value
            if (listenGeneration == generation && !manualSession && panel?.session == session && panel.phase == PanelState.Phase.LISTENING && panel.text.isBlank()) {
                dispatch(Event.ListenTimeout(session))
            }
        }, NO_SPEECH_TIMEOUT_MS)
    }

    private fun endListenInput() {
        val session = (machine.state as? VoiceStateMachine.State.Listening)?.session ?: return
        val generation = listenGeneration
        iat?.endInput()
        // 兜底：服务端迟迟不返回最终结果
        handler.postDelayed({ if (listenGeneration == generation) dispatch(Event.ListenError(session, "听写超时")) }, FINAL_WAIT_MS)
    }

    private fun stopListen() {
        listenGeneration++
        reply?.stop()
        iat?.cancel()
        iat = null
        _level.value = 0f
    }

    private fun finishRound(text: String?, error: String?) {
        val session = _panel.value?.session
        Timber.i("Voice round done: text=%s error=%s", text, error)
        diagnostic(Stage.SESSION, if (error == null) "listen_finished" else "listen_failed", session)
        val hasQuery = !text.isNullOrBlank() && error == null
        _panel.update {
            it?.copy(phase = PanelState.Phase.DONE, text = text.orEmpty(), error = error, pending = hasQuery)
        }
        if (text != null) _state.update { it.copy(lastQuery = text) }
        if (!hasQuery || session == null) {
            closePanelLater(session, PANEL_LINGER_MS)
            return
        }
        val generation = listenGeneration
        val responded = AtomicBoolean(false)
        val respond: (VoiceAnswer) -> Unit = { answer ->
            if (responded.compareAndSet(false, true)) handler.post { if (listenGeneration == generation) onAnswer(session, answer) }
        }
        try {
            diagnostic(Stage.ASSISTANT, "request", session)
            queryHandler.onQuery(text!!, respond)
        } catch (t: Throwable) {
            diagnostic(Stage.ASSISTANT, "failure", session)
            Timber.e(t, "Query handler failed")
            respond(VoiceAnswer("处理失败：${t.message}"))
        }
        // 兜底：处理方迟迟不回复也要收起浮层
        closePanelLater(session, if (HomeVoiceRuntime.enabled) 45_000L else ANSWER_TIMEOUT_MS)
    }

    /** 浮层显示回复，按需延迟执行动作；浮层已关闭或换成新一轮时丢弃。 */
    private fun onAnswer(session: Int, answer: VoiceAnswer) {
        val generation = listenGeneration
        val panel = _panel.value
        if (panel == null || panel.session != session || panel.phase != PanelState.Phase.DONE) {
            diagnostic(Stage.ASSISTANT, "stale_answer", session)
            Timber.i("Drop answer for closed panel: %s", answer.text)
            return
        }
        if (!answer.isValid()) { discardInvalidAnswer(session); return }
        if (answer.text.isNotBlank()) _state.update { it.copy(lastAnswer = answer.text) }
        diagnostic(Stage.ASSISTANT, "answer", session)
        _panel.value = panel.copy(pending = false, answer = answer.text.ifBlank { null })
        val action = answer.action
        if (action != null) {
            handler.postDelayed({
                if (listenGeneration != generation || _panel.value?.session != session) {
                    diagnostic(Stage.ACTION, "cancelled", session)
                    Timber.i("Action cancelled by user: %s", answer.text)
                    return@postDelayed
                }
                mainHandler.post {
                    if (listenGeneration != generation || _panel.value?.session != session) return@post
                    if (!answer.isValid()) {
                        handler.post { if (listenGeneration == generation) discardInvalidAnswer(session) }
                        return@post
                    }
                    if (!StartupPermissions.ready(appContext)) {
                        diagnostic(Stage.ACTION, "blocked_by_startup_permissions", session)
                        return@post
                    }
                    diagnostic(Stage.ACTION, "begin", session)
                    runCatching { action.run() }
                        .onSuccess { diagnostic(Stage.ACTION, "dispatched", session) }
                        .onFailure {
                            diagnostic(Stage.ACTION, "failure", session)
                            Timber.e(it, "Voice action failed")
                        }
                    handler.post { if (listenGeneration == generation && _panel.value?.session == session) completeSegment(session) }
                }
            }, answer.actionDelayMs)
        } else {
            closePanelLater(session, PANEL_LINGER_MS)
        }
    }

    private fun discardInvalidAnswer(session: Int) {
        if (_panel.value?.session != session) return
        diagnostic(Stage.ASSISTANT, "invalidated_answer", session)
        _panel.update { it?.copy(pending = false, answer = "连接状态已变化，本轮操作已取消") }
        closePanelLater(session, PANEL_LINGER_MS)
    }

    /** 语音模式结束整轮；手动模式只结束当前句，继续听下一句。 */
    private fun completeSegment(session: Int?) {
        if (session == null || _panel.value?.session != session) return
        queryHandler.cancelPending()
        if (manualSession) dispatch(Event.ResumeListen(session)) else dispatch(Event.Cancel)
    }

    /** 延迟必须绑定当前句，不能结束手动模式的后续句子。 */
    private fun closePanelLater(session: Int?, delayMs: Long) {
        val generation = listenGeneration
        handler.postDelayed({
            if (listenGeneration == generation && _panel.value?.session == session) {
                queryHandler.cancelPending()
                diagnostic(Stage.SESSION, if (_panel.value?.pending == true) "answer_timeout" else "panel_closed", session)
                completeSegment(session)
            }
        }, delayMs)
    }

    private fun reportError(message: String) {
        Timber.e("Voice error: %s", message)
        _state.update { it.copy(status = Status.ERROR, error = message, appliedWakeThreshold = null) }
        // 运行中出错：稍后自动恢复到等待唤醒（授权 / 初始化失败则等下次 start 重试）
        if (active && dataLoaded) {
            handler.postDelayed({ if (active) { ensureAudio(); dispatch(Event.Ready) } }, RECOVER_DELAY_MS)
        }
    }

    private fun setStatus(status: Status) {
        _state.update { it.copy(status = status, error = if (status == Status.ERROR) it.error else null) }
    }

    /** 16bit PCM 的音量，归一化到 0–1，供动画使用。 */
    private fun rms(pcm: ByteArray): Float {
        var sum = 0.0
        val samples = pcm.size / 2
        if (samples == 0) return 0f
        for (i in 0 until samples) {
            val s = (pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)
            sum += s.toDouble() * s
        }
        return (sqrt(sum / samples) / 6000.0).coerceIn(0.0, 1.0).toFloat()
    }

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

    // 参考主流语音助手：唤醒后约 5 秒没开口就收起，单句最长 30 秒（讯飞听写上限 60 秒）
    private const val NO_SPEECH_TIMEOUT_MS = 5_000L
    private const val LISTEN_TIMEOUT_MS = 30_000L
    private const val FINAL_WAIT_MS = 4_000L
    private const val PANEL_LINGER_MS = 3_000L
    // 覆盖连接恢复（16 秒）与服务器响应（12 秒），并留出调度和动作准备时间。
    private const val ANSWER_TIMEOUT_MS = 35_000L
    /** 启动唤醒失败后的静默重试间隔；用完后重置引擎再试最后一次。 */
    private val START_RETRY_DELAYS_MS = longArrayOf(300L, 1_000L)
    private const val RECOVER_DELAY_MS = 3_000L
}

