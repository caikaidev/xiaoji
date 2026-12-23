package com.fuji.xiaoji.camera

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.fuji.foundation.foreground.ForegroundAppMonitor
import com.fuji.xiaoji.websocket.ExternalAppLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** 与 SDK 监听同生命周期。仅本轮实际发起的外部预览有资格恢复原任务。 */
internal class BsdAlarmPreview(private val app: Application, private val gearNeedsPreview: () -> Boolean) {
    private val main = Handler(Looper.getMainLooper())
    private val window = BsdAlarmWindow(SystemClock::elapsedRealtime,
        { task, delay -> main.postDelayed(task, delay) }, main::removeCallbacks)
    private var target: BsdPreviewReturn? = null
    private var observation: Job? = null

    fun received(at: Long) = window.received(at)

    /** 主线程；返回值沿用档位查询的失效规则。 */
    fun handle(at: Long, source: String, trace: CameraTrace): Boolean {
        val previous = window.lastHandled
        when (window.accept(at) { finish(trace) }) {
            BsdAlarmWindow.Signal.CONTINUING -> {
                trace.log("ignored", "reason=continuous_bsd gapMs=${at - previous} quietDeadlineMs=${at + BsdAlarmWindow.SILENCE_MS}")
                return false
            }
            BsdAlarmWindow.Signal.STALE -> {
                trace.log("ignored", "reason=stale_bsd receivedAt=$at lastHandled=$previous")
                return false
            }
            BsdAlarmWindow.Signal.FIRST -> clearTarget()
        }
        val task = ExternalAppLauncher.focusedTaskAt(at)?.takeIf { candidate ->
            val before = ForegroundAppMonitor.current(app)
            before.hasExactTaskData && before.isKnown && before.displayId == 0 &&
                before.packageName == app.packageName && before.taskId == candidate
        }
        val submittedAt = SystemClock.elapsedRealtime()
        val result = HikPreviewApp.openForVehicle(app, PreviewLaunchOrigin.BSD, source, trace) ?: return false
        if (task != null && result == HikPreviewApp.Result.REQUESTED) {
            val owner = BsdPreviewReturn(task, app.packageName, HikPreviewApp.PACKAGE, submittedAt)
            target = owner
            observation = CoroutineScope(Dispatchers.Main.immediate).launch {
                ForegroundAppMonitor.snapshots.collect { top -> owner.observe(top) }
            }
            trace.log("bsd_return_armed", "originalTask=$task quietDeadlineMs=${at + BsdAlarmWindow.SILENCE_MS}")
        }
        return result != HikPreviewApp.Result.IGNORED
    }

    private fun finish(trace: CameraTrace) {
        val owner = target
        val top = if (owner != null) ForegroundAppMonitor.current(app) else null
        if (!window.isQuiet()) return // 查询期间 SDK 又收到信号，计时器会按新时间续期。
        val reason = when {
            owner == null -> "no_owned_launch"
            gearNeedsPreview() -> "gear_active"
            owner.cancelled || top == null || !owner.observe(top) -> "foreground_changed_or_unknown"
            else -> try {
                if (ExternalAppLauncher.restoreOwnTask(app, owner.originalTask)) "restore_requested" else "task_gone"
            } catch (error: RuntimeException) {
                "restore_failed_${error.javaClass.simpleName}"
            }
        }
        if (reason == "restore_requested") {
            val originalTask = owner?.originalTask
            CoroutineScope(Dispatchers.IO).launch {
                delay(1_000)
                val after = ForegroundAppMonitor.current(app)
                val observed = when {
                    !after.isKnown || !after.hasExactTaskData -> "unknown"
                    after.packageName == app.packageName && after.taskId == originalTask -> "original_task"
                    else -> "other_task"
                }
                trace.log("bsd_return_observed", "result=$observed task=${after.taskId} activity=${after.activityName}")
            }
        }
        trace.log("bsd_quiet", "result=$reason originalTask=${owner?.originalTask} top=${top?.packageName}/${top?.activityName}")
        clearTarget()
    }

    fun clearTarget() {
        observation?.cancel()
        observation = null
        target = null
    }

    fun cancel() {
        window.cancel()
        clearTarget()
    }
}
