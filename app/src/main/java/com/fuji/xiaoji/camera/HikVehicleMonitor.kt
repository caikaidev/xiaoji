package com.fuji.xiaoji.camera

import android.app.Application
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.hikauto.sdk.record.bean.BSDAlarmResponse
import com.hikauto.sdk.record.constant.RecordErrorCode
import com.hikauto.sdk.record.manager.HikRecordEngineeringTruckManager
import com.hikauto.sdk.record.manager.HikRecordNotificationManager
import com.hikauto.sdk.record.observer.HikRecordEngineeringTruckObserver
import com.hikauto.sdk.record.observer.HikRecordNotificationObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 随常驻服务订阅本机录像服务。所有页面操作及查询版本判定均在主线程执行。 */
internal class HikVehicleMonitor private constructor(private val app: Application, private val registration: CameraTrace) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var active = true
    private var revision = 0L
    private var pendingOpen: Job? = null
    private var pendingRequest: PreviewOpenRequest? = null

    private val listener = object : HikRecordNotificationObserver() {
        override fun onGearChange(gear: String?) {
            val trace = CameraTrace()
            val code = GearSignal.parseCallbackCode(gear)
            val signal = GearSignal.fromCode(code)
            val raw = gear?.let { JSONObject.quote(it.take(128)) } ?: "null"
            trace.log("gear_received", "monitor=${registration.id} code=$code rawLength=${gear?.length} raw=$raw")
            if (signal == null) {
                trace.log("ignored", "reason=unknown_gear")
                return
            }
            main.post {
                if (active) {
                    revision++
                    applyGear(signal, trace, liveCallback = true)
                } else trace.log("ignored", "reason=monitor_stopped")
            }
        }

        override fun onIOStatus(type: Int, value: Int) {
            CameraTrace().log("io_received", "monitor=${registration.id} type=$type value=$value")
        }

        override fun onPreviewChange(channel: Int) {
            CameraTrace().log("sdk_preview_changed", "monitor=${registration.id} value=$channel")
        }

        override fun onRecordMcu(value: Int) {
            registration.log("sdk_record_mcu", "value=$value")
        }

        override fun onVehicleControlStatus(type: Int, value: Int) {
            registration.log("sdk_vehicle_control", "type=$type value=$value")
        }

        override fun onStartPreview(channel: Int) {
            registration.log("sdk_preview_started", "channel=$channel")
        }

        override fun onStopPreview(channel: Int) {
            registration.log("sdk_preview_stopped", "channel=$channel")
        }

        override fun onConnectSuccess() {
            registration.log("sdk_host_connected", "observer=record")
        }

        override fun onDisConnect() {
            registration.log("sdk_host_disconnected", "observer=record")
        }

        override fun onFailed(code: Int) {
            registration.log("sdk_notification_failed", "errorCode=$code")
        }

        override fun onBSDAlarm(alarm: BSDAlarmResponse?) {
            dispatchBsdAlarm(app, alarm, this@HikVehicleMonitor, simulated = false)
        }

        override fun onServiceConnected() {
            registration.log("sdk_connected", "observer=record")
            main.post { if (active) queryGear() }
        }

        override fun onServiceDisConnected() {
            registration.log("sdk_disconnected", "observer=record")
            main.post { if (active) revision++ }
        }
    }

    private fun queryGear() {
        val request = ++revision
        val trace = CameraTrace()
        trace.log("gear_query", "monitor=${registration.id} revision=$request")
        val observer = object : HikRecordEngineeringTruckObserver() {
            override fun onQueryGearState(gear: Int) {
                main.post {
                    val signal = GearSignal.fromCode(gear)
                    trace.log("gear_reply", "code=$gear active=$active revision=$revision expected=$request")
                    when {
                        !active || request != revision -> trace.log("ignored", "reason=stale_query")
                        signal == null -> trace.log("ignored", "reason=unknown_gear")
                        else -> applyGear(signal, trace, liveCallback = false)
                    }
                }
            }

            override fun onFailure(code: Int) {
                val reason = if (code == RecordErrorCode.AE_PROT_INVALID_OPERATION) "unsupported_command" else "sdk_error"
                trace.log("query_failed", "errorCode=$code reason=$reason")
            }
        }
        scope.launch {
            val accepted = withContext(Dispatchers.IO) {
                runCatching { HikRecordEngineeringTruckManager.getInstance().queryGearState(observer) }
                    .onFailure { HikLog.w("CameraTrace id=${trace.id} stage=query_exception", it) }.getOrDefault(false)
            }
            trace.log("query_submitted", "accepted=$accepted")
        }
    }

    private fun applyGear(signal: GearSignal, trace: CameraTrace, liveCallback: Boolean) {
        val position = signal.position
        val controller = CameraPreviewController
        val request = PreviewOpenRequest(if (signal == GearSignal.REVERSE) PreviewLaunchOrigin.REVERSE else PreviewLaunchOrigin.TURN)
        // 回正仍走原清理路径；被忽略的是打开行为，不影响原始档位修订号。
        if (position != null && !PreviewLaunchFilter.allow(app, request, trace, "gear_received")) {
            cancelPendingOpen()
            // 最新物理方向已经改变，旧的暂存倒车也不能在本轮报警后重放。
            controller.discardAutomaticRecovery(trace, gearChanged = true)
            return
        }
        val resumeGear: (() -> Unit)? = position?.let { { if (active) openPreview(it, trace, liveCallback, request) } }
        if (controller.deferGearDuringBsd(trace, position, request, resumeGear)) {
            cancelPendingOpen()
            return
        }
        if (position == null) {
            cancelPendingOpen()
            val state = controller.state.value
            if (state.phase == "opening" || state.phase == "open") controller.close(trace)
            else trace.log("ignored", "reason=no_open_preview phase=${state.phase}")
            return
        }
        openPreview(position, trace, liveCallback, request)
    }

    private fun openPreview(target: String, trace: CameraTrace, liveCallback: Boolean, request: PreviewOpenRequest) {
        val source = "海康档位 $target"
        cancelPendingOpen()
        val controller = CameraPreviewController
        if (!PreviewLaunchFilter.allow(app, request, trace, "gear_open")) {
            controller.discardAutomaticRecovery(trace)
            return
        }
        val mode = CameraPositionMapping.resolve(app, target)
        val wholeInput = CameraPositionMapping.usesWholeGearFrame(app, target)
        trace.log("mapping", "target=$target mode=${mode?.name} column=${mode?.column} row=${mode?.row} wholeInput=$wholeInput")
        if (mode == null) {
            controller.close(trace)
            val message = "请标定${CameraPositionMapping.positions[target] ?: target}摄像头"
            HikLog.w("$source，$message")
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
            return
        }
        pendingRequest = request
        pendingOpen = scope.launch {
            // 快速回正再转向时等旧页退出，后续档位或报警可替换正在等待的请求。
            if (controller.state.value.phase == "closing") {
                trace.log("wait_close", "mode=$mode")
                controller.state.first { it.phase != "closing" }
            }
            runCatching {
                controller.open(app, mode, source, fullscreen = true, trace = trace, wholeInput = wholeInput,
                    diagnosticSignal = if (liveCallback) target else null, request = request)
            }.onFailure { HikLog.e("CameraTrace id=${trace.id} stage=open_failed $source", it) }
        }.also { job ->
            job.invokeOnCompletion { if (it is CancellationException) trace.log("cancelled", "target=$target") }
        }
    }

    private fun cancelPendingOpen(onlyFiltered: Boolean = false) {
        if (onlyFiltered && pendingRequest?.canCancel(onlyFiltered = true) != true) return
        pendingOpen?.cancel()
        pendingOpen = null
        pendingRequest = null
    }

    fun stop() {
        registration.log("monitor_stop", "observer=detach")
        if (registered === this) registered = null
        active = false
        scope.cancel()
        runCatching { HikRecordNotificationManager.getInstance().detachRecordNotificationObserver(listener) }
            .onSuccess { registration.log("monitor_detached", "accepted=$it") }
            .onFailure { HikLog.w("CameraTrace id=${registration.id} stage=detach_failed", it) }
    }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        private var registered: HikVehicleMonitor? = null

        /** 现场采集的样本，时间字段保留原值以便核对。只供调试测试页调用。 */
        fun simulateBsdAlarm(app: Application) {
            val sample = JSONObject().put("chanNo", 8).put("detailType", 255)
                .put("time", "2026-12-02 15:59:06").put("speed", 0)
                .put("picName", "").put("videoName", "")
            dispatchBsdAlarm(app, BSDAlarmResponse(sample), registered, simulated = true)
        }

        private fun dispatchBsdAlarm(app: Application, alarm: BSDAlarmResponse?, monitor: HikVehicleMonitor?, simulated: Boolean) {
            val receivedAt = SystemClock.elapsedRealtime()
            val trace = CameraTrace()
            val monitorId = monitor?.registration?.id
            val channel = alarm?.chanNo
            val detail = alarm?.detailType
            val alarmTime = alarm?.time?.let { JSONObject.quote(it.take(64)) } ?: "null"
            trace.log("bsd_received", "origin=${if (simulated) "mock" else "sdk"} monitor=${monitorId ?: "-"} " +
                "payload=${alarm != null} chanNo=$channel detailType=$detail alarmTime=$alarmTime " +
                "speed=${alarm?.speed} picture=${!alarm?.picName.isNullOrBlank()} video=${!alarm?.videoName.isNullOrBlank()}")
            main.post {
                if (!simulated && monitor?.active != true) {
                    trace.log("ignored", "reason=monitor_stopped")
                    return@post
                }
                val source = "${if (simulated) "模拟 " else ""}BSD 报警 chanNo=$channel detailType=$detail"
                CameraPreviewController.showBsdOverview(app, trace, receivedAt, source, simulated) { onlyFiltered ->
                    if (monitor?.active == true) {
                        // 告警接管时作废旧查询；忽略告警仅取消待开左右转，保留倒车。
                        // 保留小集普通预览的分支不回调这里。
                        if (!onlyFiltered) monitor.revision++
                        monitor.cancelPendingOpen(onlyFiltered)
                    }
                }
            }
        }

        fun start(app: Application): HikVehicleMonitor? {
            val trace = CameraTrace()
            trace.log("monitor_start", "package=${HikCameraInventory.RECORD_PACKAGE}")
            return try {
                val record = app.packageManager.getPackageInfo(HikCameraInventory.RECORD_PACKAGE, 0)
                trace.log("sdk_init", "recordVersion=${record.versionName} sdk=${com.hikauto.sdk.BuildConfig.SDK_VERSION}")
                HikRecordNotificationManager.init(app)
                HikRecordEngineeringTruckManager.init(app)
                val monitor = HikVehicleMonitor(app, trace)
                if (HikRecordNotificationManager.getInstance().attachRecordNotificationObserver(monitor.listener)) {
                    registered = monitor
                    trace.log("monitor_attached", "accepted=true")
                    monitor.queryGear()
                    monitor
                } else {
                    monitor.stop()
                    trace.log("monitor_attached", "accepted=false")
                    null
                }
            } catch (_: PackageManager.NameNotFoundException) {
                trace.log("monitor_unavailable", "reason=record_package_missing")
                null
            } catch (e: Exception) {
                HikLog.w("CameraTrace id=${trace.id} stage=monitor_failed", e)
                null
            } catch (e: LinkageError) {
                HikLog.w("CameraTrace id=${trace.id} stage=sdk_incompatible", e)
                null
            }
        }
    }
}
