package com.fuji.xiaoji.camera

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import com.fuji.xiaoji.MainActivity
import com.fuji.xiaoji.camera.BsdAlarmCountdown.Phase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.WeakHashMap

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
    private class BsdSignal(
        val context: Context, val trace: CameraTrace, val receivedAt: Long, val source: String,
        val simulated: Boolean, var page: Long?, val request: PreviewOpenRequest,
    ) {
        // 只限制同一条回调的自动恢复；下一条回调可继续复用页面。
        var triedRestore = false
    }
    private enum class WindowCheck { ALARM, HOME_CHANGE, STOPPED, RETRY }
    private val deferredGear = DeferredPreviewOpen()
    private val retryBsdWindow = Runnable { lastBsd?.let { checkBsdWindow(it, WindowCheck.RETRY) } }
    private var lastBsd: BsdSignal? = null
        set(value) {
            main.removeCallbacks(retryBsdWindow)
            field = value
        }
    private var activity = WeakReference<HikCameraActivity>(null)
    private val homes = WeakHashMap<MainActivity, Unit>()
    private var activeTrace: CameraTrace? = null
    private var foregroundRetryAt = 0L
    private val mutableState = MutableStateFlow(session.state)
    val state = mutableState.asStateFlow()

    var commandSource = "本机预览"
        private set

    private var currentOrigin = PreviewLaunchOrigin.MANUAL
    internal val reversePreviewActive: Boolean
        get() = currentOrigin == PreviewLaunchOrigin.REVERSE && (session.state.phase == "open" || session.state.phase == "opening")

    var fullscreen = false
        private set

    fun open(context: Context, mode: CameraMode, source: String = "本机预览", fullscreen: Boolean = false) {
        open(context, mode, source, fullscreen, CameraTrace())
    }

    /** false 表示命中前台页面规则并已丢弃；调用方不再等待首帧或当作打开失败。 */
    internal fun openFromMessage(context: Context, mode: CameraMode, source: String, signal: String): Boolean =
        open(context, mode, source, false, CameraTrace(), sampleSignal = signal,
            request = PreviewOpenRequest(PreviewLaunchOrigin.MESSAGE))

    /** 在测试页显式选择后，才将测试模式绑定到本次新建的业务页面。 */
    internal fun openDiagnosticPreview(context: Context, mode: CameraPreviewDiagnosticTrial.Mode) {
        open(context, CameraMode.OVERVIEW, "现场诊断", false, CameraTrace(), immediateTrial = mode)
    }

    internal fun diagnosticModeFor(token: Long) = CameraPreviewDiagnosticTrial.modeFor(token)

    internal fun showBsdOverview(
        context: Context, trace: CameraTrace, receivedAt: Long, source: String, simulated: Boolean,
        cancelPendingGear: (onlyFiltered: Boolean) -> Unit,
    ) {
        checkMain()
        val request = PreviewOpenRequest(PreviewLaunchOrigin.BSD)
        if (!PreviewLaunchFilter.allow(context, request, trace, "bsd_received")) {
            // 丢弃旧的待开转向和报警恢复，不能在离开匹配页面后再补开。
            cancelPendingGear(true)
            lastBsd?.let(::suppressBsdRecovery)
            return
        }
        val previous = lastBsd
        val owner = activity.get()
        if (session.keepPreviewDuringBsd(previous?.page, owner != null && !owner.isFinishing && !owner.isDestroyed)) {
            trace.log("bsd_keep_preview", "page=${session.token} mode=${session.state.mode} phase=${session.state.phase} source=$commandSource")
            return
        }
        cancelPendingGear(false)
        if (session.state.phase == "open" && (owner == null || owner.isDestroyed)) {
            trace.log("bsd_owner_gone", "page=${session.token}")
            session.detach(session.token)
            activity.clear()
            publish()
        }
        val finishing = owner?.isFinishing == true
        val page = session.currentBsdPage(previous?.page, finishing)
        val signal = BsdSignal(context.applicationContext, trace, receivedAt, source, simulated, page, request)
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
        if (lastBsd !== signal) return
        if (!PreviewLaunchFilter.allow(signal.context, signal.request, signal.trace, "bsd_open")) {
            suppressBsdRecovery(signal)
            return
        }
        if (session.state.phase == "closing") {
            signal.trace.log("wait_close", "target=overview page=${session.token}")
            return // detach 释放旧页面后再开，只重放最新一次报警。
        }
        runCatching {
            if (open(signal.context, CameraMode.OVERVIEW, signal.source, true, signal.trace, bsdSignal = true,
                    diagnosticSignal = if (signal.simulated) null else "bsd", request = signal.request)) {
                checkBsdWindow(signal, WindowCheck.ALARM)
            } else suppressBsdRecovery(signal)
        }.onFailure { HikLog.e("CameraTrace id=${signal.trace.id} stage=open_failed ${signal.source}", it) }
    }

    internal fun deferGearDuringBsd(
        trace: CameraTrace, position: String?, request: PreviewOpenRequest, afterAlarm: (() -> Unit)?,
    ): Boolean {
        // 已被忽略的告警只等待清理旧页，不能继续阻塞新收到的合法方向。
        if (!deferredGear.defer(lastBsd?.request, request, afterAlarm)) return false
        trace.log("bsd_gear_deferred", "position=${position ?: "neutral"}")
        return true
    }

    private fun discardDeferredGear(trace: CameraTrace, onlyFiltered: Boolean = true) {
        if (deferredGear.discard(onlyFiltered)) {
            trace.log("bsd_gear_discarded", "reason=foreground_page_match onlyFiltered=$onlyFiltered")
        }
    }

    internal fun discardAutomaticRecovery(trace: CameraTrace, gearChanged: Boolean = false) {
        discardDeferredGear(trace, onlyFiltered = !gearChanged)
        lastBsd?.let(::suppressBsdRecovery)
    }

    /** 保留已存在的截止时间供旧页清理，不续期、不再置前；仅丢弃受规则影响的暂存方向。 */
    private fun suppressBsdRecovery(signal: BsdSignal) {
        if (lastBsd !== signal) return
        signal.request.discard()
        main.removeCallbacks(retryBsdWindow)
        discardDeferredGear(signal.trace)
    }

    private fun Activity.bsdWindow(): BsdWindow? {
        if (isFinishing || isDestroyed) return null
        val decor = window.peekDecorView() ?: return null
        val displayId = decor.display?.displayId.takeIf { decor.isAttachedToWindow }
        return BsdWindow(displayId, taskId, displayId != null && hasWindowFocus())
    }

    private data class BsdWindows(
        val home: BsdWindow?, val preview: BsdWindow?, val frameAgeMs: Long?, val action: BsdPreviewAction,
    )

    private fun bsdWindows(signal: BsdSignal): BsdWindows {
        val owner = activity.get()
        val preview = owner?.bsdWindow()
        val windows = homes.keys.mapNotNull { it.bsdWindow() }
        val home = windows.firstOrNull { it.focused && it.displayId == preview?.displayId }
            ?: windows.firstOrNull { it.focused } ?: windows.firstOrNull { it.displayId == preview?.displayId }
        val age = owner?.currentFrameAgeMs()
        val state = session.state
        val action = bsdPreviewAction(home, preview, state, signal.page == session.token && fullscreen, age,
            stopped = owner?.lifecycle?.currentState == Lifecycle.State.CREATED)
        return BsdWindows(home, preview, age, action)
    }

    private fun displayPhase(signal: BsdSignal): Phase =
        if (bsdWindows(signal).action == BsdPreviewAction.SHOWING) Phase.SHOWING_PICTURE
        else Phase.WAITING_FOR_PICTURE

    internal fun homeWindowChanged(home: MainActivity) {
        homes[home] = Unit
        val signal = lastBsd ?: return
        // 在当前窗口回调结束后读取实时焦点，并丢弃被关闭或被新告警接替的任务。
        main.post {
            if (lastBsd === signal) {
                syncBsdTimer()
                checkBsdWindow(signal, WindowCheck.HOME_CHANGE)
            }
        }
    }

    private fun checkBsdWindow(signal: BsdSignal, trigger: WindowCheck) {
        if (lastBsd !== signal) return
        if (!PreviewLaunchFilter.allow(activity.get() ?: signal.context, signal.request, signal.trace,
                "bsd_window_${trigger.name.lowercase()}")) {
            suppressBsdRecovery(signal)
            return
        }
        val windows = bsdWindows(signal)
        val opening = signal.page == session.token && session.state.phase == "opening" && activity.get() == null
        val owner = activity.get()
        // 每条真实或模拟报警都将已打开的原页带回前台，焦点和帧状态仅决定展示计时。
        val requestExisting = trigger == WindowCheck.ALARM && session.hasOpenBsdPage(signal.page,
            ownerAvailable = owner != null && !owner.isFinishing && !owner.isDestroyed)
        val restore = !signal.triedRestore && (windows.action == BsdPreviewAction.BRING_TO_FRONT || opening)
        val allowed = SystemClock.uptimeMillis() >= foregroundRetryAt
        signal.trace.log("bsd_window_decision", "page=${signal.page} trigger=$trigger action=${windows.action} " +
            "home=${windows.home} preview=${windows.preview} frameAgeMs=${windows.frameAgeMs} " +
            "alarmBringToFront=$requestExisting requestFront=${requestExisting || restore && allowed}")
        if (requestExisting) {
            bringToFront(signal.context, signal.trace, signal.request)
            return
        }
        // 启动中的旧请求允许完成交接；只有仍属于本次报警才在冷却结束后复核一次。
        if (restore && !allowed && trigger != WindowCheck.RETRY) {
            main.removeCallbacks(retryBsdWindow)
            main.postAtTime(retryBsdWindow, foregroundRetryAt)
        }
        if (!restore || !allowed) return
        signal.triedRestore = true
        runCatching { bringToFront(signal.context, signal.trace, signal.request) }
            .onFailure { signal.trace.log("foreground_failed", "page=${signal.page} error=${it.javaClass.simpleName}") }
    }

    private fun syncBsdTimer(newSignal: Boolean = false) {
        val signal = lastBsd ?: return
        val phase = displayPhase(signal)
        val startedAt = SystemClock.elapsedRealtime()
        if (bsdCountdown.update(phase, newSignal, allowUpdate = !signal.request.ignored) { expired -> onBsdTimeout(expired, startedAt) }) {
            signal.trace.log("bsd_display_timer", "page=${signal.page} phase=$phase timeoutMs=${phase.durationMs}")
        }
    }

    private fun onBsdTimeout(phase: Phase, startedAt: Long) {
        val signal = lastBsd ?: return
        if (!signal.request.ignored && displayPhase(signal) != phase) {
            syncBsdTimer()
            return
        }
        val owner = activity.get()
        val owned = session.currentBsdPage(signal.page, owner?.isFinishing == true) != null
        val now = SystemClock.elapsedRealtime()
        signal.trace.log(if (phase == Phase.SHOWING_PICTURE) "bsd_timeout" else "bsd_display_unavailable",
            "page=${signal.page} visible=${session.state.visible} focus=${owner?.hasWindowFocus()} " +
            "ready=${session.state.frameReady} error=${session.state.error} phaseMs=${now - startedAt} silenceMs=${now - signal.receivedAt} close=$owned ignored=${signal.request.ignored}")
        val resumeGear = deferredGear.take()
        lastBsd = null
        if (owned) close(signal.trace)
        resumeGear?.invoke()
    }

    private fun cancelBsdSignal(reason: String) {
        val signal = lastBsd ?: return
        lastBsd = null
        deferredGear.discard(onlyFiltered = false)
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
        request: PreviewOpenRequest = PreviewOpenRequest(PreviewLaunchOrigin.MANUAL),
    ): Boolean {
        checkMain()
        val owner = activity.get()
        // 位于状态修改之前；档位等待旧页面退出后也从这里复核。
        if (!PreviewLaunchFilter.allow(owner ?: context, request, trace, "open")) {
            discardAutomaticRecovery(trace)
            return false
        }
        val before = session.state
        // 按最终画面去重，档位、报警类型和来源字符串都不参与判断。
        val reuse = fullscreen && before.isCurrentMode(mode, wholeInput)
        val launch = !reuse && session.open(mode, wholeInput)
        val token = session.token
        autoCapture.requested(token, sampleSignal, mode, session.state.renderMode, trace.id, trace.startedAt)
        claimPreview(bsdSignal, trace)
        currentOrigin = request.origin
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
            if (before.backgrounded && !bsdSignal && owner != null && SystemClock.uptimeMillis() >= foregroundRetryAt) {
                return bringToFront(context, trace, request)
            }
            return true
        }
        activeTrace = trace
        trace.log(if (launch) "launch" else "switch", "page=${session.token} source=$source mode=$mode " +
            "renderMode=${session.state.renderMode} previous=${before.mode} phase=${before.phase} owner=${owner != null} fullscreen=$fullscreen")
        this.fullscreen = fullscreen
        publish()
        if (!launch) {
            if (owner == null) return true
            owner.applyRequestedMode(mode)
            if (!bsdSignal && !session.state.visible) return bringToFront(context, trace, request)
            return true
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
        return true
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

    private fun bringToFront(context: Context, trace: CameraTrace, request: PreviewOpenRequest): Boolean {
        if (!PreviewLaunchFilter.allow(activity.get() ?: context, request, trace, "bring_to_front")) {
            lastBsd?.takeIf { it.request === request }?.let(::suppressBsdRecovery)
            return false
        }
        trace.log("foreground_request", "page=${session.token} phase=${session.state.phase} attached=${activity.get() != null}")
        main.removeCallbacks(retryBsdWindow)
        foregroundRetryAt = SystemClock.uptimeMillis() + LAUNCH_TIMEOUT_MS
        val alarm = lastBsd?.page == session.token
        val owner = activity.get()?.takeIf { alarm && !it.isFinishing && !it.isDestroyed }
        // 从已有 Activity 发起会沿用它所在的任务，避免 NEW_TASK 按 affinity 另选任务。
        val caller = owner ?: context
        val intent = Intent(caller, HikCameraActivity::class.java)
            .putExtra(EXTRA_TOKEN, session.token)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        if (owner == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (alarm) intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        caller.startActivity(intent)
        return true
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
        if (activity.get() !== owner) return
        signal.trace.log("bsd_page_stopped", "page=$page phase=${session.state.phase} finishing=${owner.isFinishing} " +
            "changingConfig=${owner.isChangingConfigurations} triedRestore=${signal.triedRestore}")
        if (owner.isFinishing || signal.triedRestore) return
        main.post {
            if (lastBsd === signal && activity.get() === owner && !owner.isFinishing &&
                session.state.phase == "open" && session.state.backgrounded) {
                checkBsdWindow(signal, WindowCheck.STOPPED)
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
        pageLog(token, "detached", "phase=${session.state.phase} finishing=${owner.isFinishing} " +
            "changingConfig=${owner.isChangingConfigurations}")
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
