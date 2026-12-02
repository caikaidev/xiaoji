package com.fuji.xiaoji.camera

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
    private val main = Handler(Looper.getMainLooper())
    private val bsdCountdown = BsdAlarmCountdown(
        schedule = { task, delay -> main.postDelayed(task, delay) },
        unschedule = { task -> main.removeCallbacks(task) },
    )
    private data class BsdSignal(val trace: CameraTrace, val deadline: Long, var page: Long? = null)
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

    /** 在测试页显式选择后，才将测试模式绑定到本次新建的业务页面。 */
    internal fun openDiagnosticPreview(context: Context, mode: CameraPreviewDiagnosticTrial.Mode) {
        open(context, CameraMode.OVERVIEW, "现场诊断", false, CameraTrace()) { token ->
            CameraPreviewDiagnosticTrial.bindImmediate(token, mode)
            mode
        }
    }

    internal fun diagnosticModeFor(token: Long) = CameraPreviewDiagnosticTrial.modeFor(token)

    /** 以 SDK 回调到达为起点，等待旧页面退出的时间也计入无信号超时。 */
    internal fun beginBsdSignal(trace: CameraTrace, receivedAt: Long): Boolean {
        checkMain()
        val deadline = receivedAt + BsdAlarmCountdown.TIMEOUT_MS
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0 || (lastBsd?.deadline ?: 0L) > deadline) {
            trace.log("ignored", "reason=stale_bsd_callback remainingMs=$remaining")
            return false
        }
        val previous = lastBsd
        val finishing = activity.get()?.isFinishing == true
        // 开页检查也可能跨过截止时间，续期时就接手旧报警页的关闭责任。
        val signal = BsdSignal(trace, deadline, session.currentBsdPage(previous?.page, finishing))
        lastBsd = signal
        trace.log(if (previous == null) "bsd_timer_started" else "bsd_timer_renewed",
            "previousId=${previous?.trace?.id} gapMs=${previous?.let { deadline - it.deadline }} " +
                "timeoutMs=${BsdAlarmCountdown.TIMEOUT_MS} remainingMs=$remaining")
        // 物理返回刚执行 finish 时，onDestroy 尚未解绑。让新报警等待旧相机释放。
        if (finishing && session.state.phase == "open") {
            session.close()
            publish()
        }
        bsdCountdown.renew((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)) {
            val owned = session.currentBsdPage(signal.page, activity.get()?.isFinishing == true) != null
            trace.log("bsd_timeout", "page=${signal.page} silenceMs=${SystemClock.elapsedRealtime() - receivedAt} close=$owned")
            lastBsd = null
            if (owned) close(trace)
        }
        return true
    }

    internal fun isBsdSignalActive(): Boolean =
        lastBsd?.let { SystemClock.elapsedRealtime() < it.deadline } == true

    internal fun cancelBsdSignal(reason: String) {
        val signal = lastBsd ?: return
        lastBsd = null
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
        trialForNewPage: ((Long) -> CameraPreviewDiagnosticTrial.Mode?)? = null,
    ) {
        checkMain()
        // 等待上一页退出期间，新的指令或到期的定时器都能撤销这次报警开页。
        if (bsdSignal) {
            if (lastBsd?.trace !== trace || !isBsdSignalActive()) {
                trace.log("ignored", "reason=stale_bsd_open")
                return
            }
        }
        val owner = activity.get()
        val before = session.state
        // 按最终画面去重，档位、报警类型和来源字符串都不参与判断。
        if (fullscreen && session.state.isCurrentMode(mode)) {
            claimPreview(bsdSignal)
            trace.log("reuse", "page=${session.token} activeId=${activeTrace?.id} mode=$mode " +
                "phase=${before.phase} ready=${before.frameReady} visible=${before.visible} fullscreen=${this.fullscreen}")
            if (!this.fullscreen) {
                this.fullscreen = true
                commandSource = source
                owner?.applyFullscreenControls()
            }
            if (session.state.backgrounded && owner != null && SystemClock.uptimeMillis() >= foregroundRetryAt) {
                bringToFront(context, trace)
            }
            return
        }
        val launch = session.open(mode)
        claimPreview(bsdSignal)
        activeTrace = trace
        trace.log(if (launch) "launch" else "switch", "page=${session.token} source=$source mode=$mode " +
            "previous=${before.mode} phase=${before.phase} owner=${owner != null} fullscreen=$fullscreen")
        commandSource = source
        this.fullscreen = fullscreen
        publish()
        if (!launch) {
            if (owner == null) return
            owner.applyRequestedMode(mode)
            if (!session.state.visible) bringToFront(context, trace)
            return
        }
        val token = session.token
        trialForNewPage?.invoke(token)?.let { trace.log("diagnostic_bound", "page=$token trial=$it") }
        try {
            context.startActivity(Intent(context, HikCameraActivity::class.java)
                .putExtra(EXTRA_TOKEN, token).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            main.postDelayed({
                if (activity.get() == null && session.token == token && session.state.phase in setOf("opening", "closing")) {
                    pageLog(token, "launch_timeout", "launchId=${trace.id} phase=${session.state.phase}")
                    if (lastBsd?.page == token) cancelBsdSignal("launch_timeout")
                    CameraPreviewDiagnosticTrial.finish(token)
                    session.launchTimeout(token)
                    publish()
                }
            }, LAUNCH_TIMEOUT_MS)
        } catch (e: Exception) {
            trace.log("launch_failed", "page=$token error=${e.javaClass.simpleName}")
            if (lastBsd?.page == token) cancelBsdSignal("launch_failed")
            CameraPreviewDiagnosticTrial.finish(token)
            session.launchTimeout(token)
            publish()
            throw e
        }
    }

    private fun claimPreview(bsdSignal: Boolean) {
        if (bsdSignal) lastBsd?.page = session.token else cancelBsdSignal("other_open")
    }

    private fun bringToFront(context: Context, trace: CameraTrace) {
        trace.log("foreground_request", "page=${session.token}")
        context.startActivity(Intent(context, HikCameraActivity::class.java)
            .putExtra(EXTRA_TOKEN, session.token)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        foregroundRetryAt = SystemClock.uptimeMillis() + LAUNCH_TIMEOUT_MS
    }

    fun close() = close(CameraTrace())

    internal fun close(trace: CameraTrace) {
        checkMain()
        cancelBsdSignal("close")
        trace.log("close", "page=${session.token} activeId=${activeTrace?.id} phase=${session.state.phase} mode=${session.state.mode}")
        CameraPreviewDiagnosticTrial.finish(session.token)
        session.close()
        publish()
        activity.get()?.finish()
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

    fun previewStatus(owner: HikCameraActivity, ready: Boolean, error: String?) {
        if (activity.get() !== owner) return
        if (session.state.frameReady != ready || session.state.error != error) {
            pageLog(session.token, "preview_state", "mode=${session.state.mode} ready=$ready error=${error ?: "-"}")
        }
        session.update(session.token, frameReady = ready, error = error)
        publish()
    }

    fun selected(owner: HikCameraActivity, mode: CameraMode) {
        if (activity.get() === owner) { session.select(session.token, mode); publish() }
    }

    fun detach(owner: HikCameraActivity, token: Long) {
        if (activity.get() != null && activity.get() !== owner) return
        if (activity.get() === owner) activity.clear()
        if (lastBsd?.page == token) cancelBsdSignal("detached")
        CameraPreviewDiagnosticTrial.finish(token)
        pageLog(token, "detached", "phase=${session.state.phase}")
        session.detach(token)
        publish()
    }

    internal fun pageLog(token: Long, stage: String, details: String) {
        val trace = activeTrace.takeIf { token == session.token }
        if (trace != null) trace.log(stage, "page=$token $details")
        else HikLog.i("CameraTrace id=- stage=$stage page=$token $details")
    }

    private fun publish() { mutableState.value = session.state }
    private fun checkMain() { check(Looper.myLooper() == Looper.getMainLooper()) }
}
