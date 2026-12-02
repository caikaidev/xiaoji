package com.fuji.xiaoji.camera

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.fuji.xiaoji.camera.BsdAlarmCountdown.Phase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference

/** 续期和超时只接手仍在启动或显示的同一个报警页。 */
internal fun CameraPreviewSession.currentBsdPage(page: Long?, finishing: Boolean): Long? =
    page?.takeIf { it == token && !finishing && (state.phase == "opening" || state.phase == "open") }

/** H5/原生入口共用的设备执行器；未来 WS 适配器也调用这里，不另起一套摄像头生命周期。 */
object CameraPreviewController {
    private const val LAUNCH_TIMEOUT_MS = 5_000L
    const val EXTRA_TOKEN = "camera.commandToken"
    private val session = CameraPreviewSession()
    internal val autoCapture = CameraPreviewAutoCapture()
    private val main = Handler(Looper.getMainLooper())
    private val bsdCountdown = BsdAlarmCountdown(
        schedule = { task, delay -> main.postDelayed(task, delay) },
        unschedule = { task -> main.removeCallbacks(task) },
    )
    private data class BsdSignal(
        val context: Context, val trace: CameraTrace, val receivedAt: Long, val source: String,
        val simulated: Boolean, var page: Long?, var triedRestore: Boolean,
    )
    private var deferredGear: (() -> Unit)? = null
    private var lastBsd: BsdSignal? = null
    private var activity = WeakReference<HikCameraActivity>(null)
    private var activeTrace: CameraTrace? = null
    private var foregroundRetryAt = 0L
    private val mutableState = MutableStateFlow(session.state)
    val state = mutableState.asStateFlow()

    var commandSource = "本机预览"
        private set

    var fullscreen = false
        private set

    fun open(context: Context, mode: CameraMode, source: String = "本机预览", fullscreen: Boolean = false) {
        open(context, mode, source, fullscreen, CameraTrace())
    }

    internal fun openFromMessage(context: Context, mode: CameraMode, source: String, signal: String) {
        open(context, mode, source, false, CameraTrace(), sampleSignal = signal)
    }

    /** 在测试页显式选择后，才将测试模式绑定到本次新建的业务页面。 */
    internal fun openDiagnosticPreview(context: Context, mode: CameraPreviewDiagnosticTrial.Mode) {
        open(context, CameraMode.OVERVIEW, "现场诊断", false, CameraTrace(), immediateTrial = mode)
    }

    internal fun diagnosticModeFor(token: Long) = CameraPreviewDiagnosticTrial.modeFor(token)

    internal fun showBsdOverview(context: Context, trace: CameraTrace, receivedAt: Long, source: String, simulated: Boolean) {
        checkMain()
        val previous = lastBsd
        val finishing = activity.get()?.isFinishing == true
        val page = session.currentBsdPage(previous?.page, finishing)
        val signal = BsdSignal(context.applicationContext, trace, receivedAt, source, simulated,
            page, page != null && previous?.triedRestore == true)
        lastBsd = signal
        val gapMs = previous?.let { receivedAt - it.receivedAt }
        // 久未上报后是新的一轮，即使旧页面一直等不到画面，也要给这次请求完整的开页机会。
        if (gapMs != null && gapMs >= Phase.SHOWING_PICTURE.durationMs) bsdCountdown.cancel()
        trace.log("bsd_route", "target=overview gapMs=$gapMs " +
            "dispatchMs=${SystemClock.elapsedRealtime() - receivedAt}")
        if (finishing && session.state.phase == "open") {
            session.close()
            publish()
        }
        syncBsdTimer(newSignal = true)
        openBsdPage(signal)
    }

    private fun openBsdPage(signal: BsdSignal) {
        if (session.state.phase == "closing") {
            signal.trace.log("wait_close", "target=overview page=${session.token}")
            return // detach 释放旧页面后再开，只重放最新一次报警。
        }
        runCatching {
            open(signal.context, CameraMode.OVERVIEW, signal.source, true, signal.trace, bsdSignal = true,
                diagnosticSignal = if (signal.simulated) null else "bsd")
            // 系统可能接受了启动请求却没有创建页面。后续报警可以重试已有的页面编号。
            if (session.state.phase == "opening" && activity.get() == null && SystemClock.uptimeMillis() >= foregroundRetryAt) {
                bringToFront(signal.context, signal.trace)
            }
        }.onFailure { HikLog.e("CameraTrace id=${signal.trace.id} stage=open_failed ${signal.source}", it) }
    }

    internal fun deferGearDuringBsd(trace: CameraTrace, position: String?, afterAlarm: (() -> Unit)?): Boolean {
        if (lastBsd == null) return false
        deferredGear = afterAlarm
        trace.log("bsd_gear_deferred", "position=${position ?: "neutral"}")
        return true
    }

    private fun displayPhase(signal: BsdSignal): Phase {
        val owner = activity.get()
        val focused = owner != null && !owner.isFinishing && owner.hasWindowFocus()
        val showing = signal.page == session.token && fullscreen && session.state.showsOverviewPicture(focused)
        return if (showing) Phase.SHOWING_PICTURE else Phase.WAITING_FOR_PICTURE
    }

    private fun syncBsdTimer(newSignal: Boolean = false) {
        val signal = lastBsd ?: return
        val phase = displayPhase(signal)
        val startedAt = SystemClock.elapsedRealtime()
        if (bsdCountdown.update(phase, newSignal) { expired -> onBsdTimeout(expired, startedAt) }) {
            signal.trace.log("bsd_display_timer", "page=${signal.page} phase=$phase timeoutMs=${phase.durationMs}")
        }
    }

    private fun onBsdTimeout(phase: Phase, startedAt: Long) {
        val signal = lastBsd ?: return
        if (displayPhase(signal) != phase) {
            syncBsdTimer()
            return
        }
        val owner = activity.get()
        val owned = session.currentBsdPage(signal.page, owner?.isFinishing == true) != null
        val now = SystemClock.elapsedRealtime()
        signal.trace.log(if (phase == Phase.SHOWING_PICTURE) "bsd_timeout" else "bsd_display_unavailable",
            "page=${signal.page} visible=${session.state.visible} focus=${owner?.hasWindowFocus()} " +
            "ready=${session.state.frameReady} error=${session.state.error} phaseMs=${now - startedAt} silenceMs=${now - signal.receivedAt} close=$owned")
        val resumeGear = deferredGear
        lastBsd = null
        deferredGear = null
        if (owned) close(signal.trace)
        resumeGear?.invoke()
    }

    private fun cancelBsdSignal(reason: String) {
        val signal = lastBsd ?: return
        lastBsd = null
        deferredGear = null
        bsdCountdown.cancel()
        signal.trace.log("bsd_timer_cancelled", "reason=$reason page=${signal.page}")
    }

    internal fun open(
        context: Context,
        mode: CameraMode,
        source: String,
        fullscreen: Boolean,
        trace: CameraTrace,
        bsdSignal: Boolean = false,
        wholeInput: Boolean = false,
        diagnosticSignal: String? = null,
        immediateTrial: CameraPreviewDiagnosticTrial.Mode? = null,
        sampleSignal: String? = diagnosticSignal,
    ) {
        checkMain()
        val owner = activity.get()
        val before = session.state
        // 按最终画面去重，档位、报警类型和来源字符串都不参与判断。
        val reuse = fullscreen && before.isCurrentMode(mode, wholeInput)
        val launch = !reuse && session.open(mode, wholeInput)
        val token = session.token
        autoCapture.requested(token, sampleSignal, mode, session.state.renderMode, trace.id, trace.startedAt)
        claimPreview(bsdSignal, trace)
        commandSource = source
        if (!reuse || diagnosticSignal != null) CameraPreviewDiagnosticTrial.finishIfOtherSignal(token, diagnosticSignal)
        val bound = when {
            launch && immediateTrial != null -> immediateTrial.also { CameraPreviewDiagnosticTrial.bindImmediate(token, it) }
            diagnosticSignal != null -> CameraPreviewDiagnosticTrial.bind(token, signal = diagnosticSignal,
                currentMode = if (launch) null else owner?.streamPolicy)
            else -> null
        }
        if (bound != null) trace.log("diagnostic_bound", "page=$token trial=$bound signal=${diagnosticSignal ?: "manual"}")
        if (reuse) {
            trace.log("reuse", "page=$token activeId=${activeTrace?.id} source=$source mode=$mode renderMode=${before.renderMode} " +
                "phase=${before.phase} ready=${before.frameReady} visible=${before.visible} fullscreen=${this.fullscreen}")
            if (!this.fullscreen) {
                this.fullscreen = true
                owner?.applyFullscreenControls()
            }
            if (bound != null || sampleSignal != null) owner?.sampleCurrentMode(manualBound = bound != null)
            syncBsdTimer()
            val coveredAlarm = bsdSignal && before.visible && before.frameReady && owner?.hasWindowFocus() == false
            if ((before.backgrounded || coveredAlarm) && owner != null && SystemClock.uptimeMillis() >= foregroundRetryAt) {
                bringToFront(context, trace)
            }
            return
        }
        activeTrace = trace
        trace.log(if (launch) "launch" else "switch", "page=${session.token} source=$source mode=$mode " +
            "renderMode=${session.state.renderMode} previous=${before.mode} phase=${before.phase} owner=${owner != null} fullscreen=$fullscreen")
        this.fullscreen = fullscreen
        publish()
        if (!launch) {
            if (owner == null) return
            owner.applyRequestedMode(mode)
            if (!session.state.visible) bringToFront(context, trace)
            return
        }
        try {
            foregroundRetryAt = SystemClock.uptimeMillis() + LAUNCH_TIMEOUT_MS
            context.startActivity(Intent(context, HikCameraActivity::class.java)
                .putExtra(EXTRA_TOKEN, token).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            if (!bsdSignal) guardLaunch(token, trace)
        } catch (e: Exception) {
            trace.log("launch_failed", "page=$token error=${e.javaClass.simpleName}")
            if (lastBsd?.page == token) cancelBsdSignal("launch_failed")
            CameraPreviewDiagnosticTrial.finish(token)
            session.launchTimeout(token)
            publish()
            throw e
        }
    }

    private fun guardLaunch(token: Long, trace: CameraTrace) {
        main.postDelayed({
            if (activity.get() == null && session.token == token && lastBsd?.page != token &&
                session.state.phase in setOf("opening", "closing")) {
                pageLog(token, "launch_timeout", "launchId=${trace.id} phase=${session.state.phase}")
                CameraPreviewDiagnosticTrial.finish(token)
                session.launchTimeout(token)
                publish()
            }
        }, LAUNCH_TIMEOUT_MS)
    }

    private fun claimPreview(bsdSignal: Boolean, trace: CameraTrace) {
        if (bsdSignal) {
            lastBsd?.page = session.token
        } else {
            val pendingAlarmPage = lastBsd?.page == session.token && session.state.phase == "opening" && activity.get() == null
            cancelBsdSignal("other_open")
            if (pendingAlarmPage) guardLaunch(session.token, trace)
        }
    }

    private fun bringToFront(context: Context, trace: CameraTrace) {
        trace.log("foreground_request", "page=${session.token} phase=${session.state.phase} attached=${activity.get() != null}")
        foregroundRetryAt = SystemClock.uptimeMillis() + LAUNCH_TIMEOUT_MS
        context.startActivity(Intent(context, HikCameraActivity::class.java)
            .putExtra(EXTRA_TOKEN, session.token)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }

    fun close() = close(CameraTrace())

    internal fun close(trace: CameraTrace) {
        checkMain()
        autoCapture.clear(session.token)
        cancelBsdSignal("close")
        trace.log("close", "page=${session.token} activeId=${activeTrace?.id} phase=${session.state.phase} mode=${session.state.mode}")
        CameraPreviewDiagnosticTrial.finish(session.token)
        val owner = activity.get()
        // 尚未 attach 的页面未持有相机，直接失效；旧 Intent 到达时会被 attach 拒绝。
        if (owner == null) session.detach(session.token) else session.close()
        publish()
        owner?.finish()
    }

    fun attach(owner: HikCameraActivity, token: Long): CameraMode? {
        checkMain()
        if (!session.attach(token)) {
            pageLog(token, "attach_rejected", "currentPage=${session.token} phase=${session.state.phase}")
            return null
        }
        pageLog(token, "attached", "mode=${session.state.mode}")
        foregroundRetryAt = 0L
        activity = WeakReference(owner)
        publish()
        return session.state.mode
    }

    fun update(owner: HikCameraActivity, visible: Boolean? = null, frameReady: Boolean? = null, error: String? = null) {
        if (activity.get() !== owner) return
        if (visible != null && visible != session.state.visible) pageLog(session.token, "visibility", "visible=$visible")
        if (visible == true) foregroundRetryAt = 0L
        session.update(session.token, visible ?: session.state.visible, frameReady ?: session.state.frameReady, error ?: session.state.error)
        publish()
    }

    internal fun windowFocusChanged(owner: HikCameraActivity, hasFocus: Boolean) {
        if (activity.get() !== owner || lastBsd?.page != session.token) return
        pageLog(session.token, "window_focus", "focused=$hasFocus")
        syncBsdTimer()
    }

    internal fun alarmPageStopped(owner: HikCameraActivity) {
        val signal = lastBsd ?: return
        val page = signal.page ?: return
        if (activity.get() !== owner || owner.isFinishing || signal.triedRestore) return
        main.post {
            val current = lastBsd ?: return@post
            if (current.page == page && !current.triedRestore && activity.get() === owner && !owner.isFinishing &&
                session.state.backgrounded && session.state.phase == "open" && SystemClock.uptimeMillis() >= foregroundRetryAt) {
                current.triedRestore = true
                runCatching { bringToFront(current.context, current.trace) }
                    .onFailure { current.trace.log("foreground_failed", "page=$page error=${it.javaClass.simpleName}") }
            }
        }
    }

    fun previewStatus(owner: HikCameraActivity, ready: Boolean, error: String?) {
        if (activity.get() !== owner) return
        if (session.state.frameReady != ready || session.state.error != error) {
            pageLog(session.token, "preview_state", "mode=${session.state.mode} ready=$ready error=${error ?: "-"}")
        }
        session.update(session.token, frameReady = ready, error = error)
        publish()
    }

    fun selected(owner: HikCameraActivity, mode: CameraMode, wholeInput: Boolean = false) {
        if (activity.get() === owner) { session.select(session.token, mode, wholeInput); publish() }
    }

    fun detach(owner: HikCameraActivity, token: Long) {
        if (activity.get() != null && activity.get() !== owner) return
        autoCapture.clear(token)
        if (activity.get() === owner) activity.clear()
        if (lastBsd?.page == token) cancelBsdSignal("detached")
        CameraPreviewDiagnosticTrial.finish(token)
        pageLog(token, "detached", "phase=${session.state.phase}")
        session.detach(token)
        publish()
        val waiting = lastBsd
        if (waiting != null && waiting.page == null && session.state.phase == "closed") openBsdPage(waiting)
    }

    internal fun pageLog(token: Long, stage: String, details: String) {
        val trace = activeTrace.takeIf { token == session.token }
        if (trace != null) trace.log(stage, "page=$token $details")
        else HikLog.i("CameraTrace id=- stage=$stage page=$token $details")
    }

    private fun publish() {
        mutableState.value = session.state
        syncBsdTimer()
    }

    private fun checkMain() { check(Looper.myLooper() == Looper.getMainLooper()) }
}
