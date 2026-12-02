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
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var active = true
    private var revision = 0L
    private var pendingOpen: Job? = null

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
            val receivedAt = SystemClock.elapsedRealtime()
            val trace = CameraTrace()
            val channel = alarm?.chanNo
            val detail = alarm?.detailType
            val alarmTime = alarm?.time?.let { JSONObject.quote(it.take(64)) } ?: "null"
            trace.log("bsd_received", "monitor=${registration.id} payload=${alarm != null} chanNo=$channel detailType=$detail " +
                "alarmTime=$alarmTime speed=${alarm?.speed} picture=${!alarm?.picName.isNullOrBlank()} video=${!alarm?.videoName.isNullOrBlank()}")
            main.post {
                if (!active) {
                    trace.log("ignored", "reason=monitor_stopped")
                    return@post
                }
                if (!CameraPreviewController.beginBsdSignal(trace, receivedAt)) return@post
                revision++ // 已发出的档位查询不可覆盖刚到的报警。
                trace.log("bsd_route", "target=overview reason=bsd_callback")
                openPreview("overview", "BSD 报警 chanNo=$channel detailType=$detail", trace,
                    liveCallback = true, bsdSignal = true)
            }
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
        if (position == null) {
            val controller = CameraPreviewController
            if (controller.isBsdSignalActive()) {
                trace.log("ignored", "reason=bsd_owns_preview")
                return
            }
            pendingOpen?.cancel()
            val state = controller.state.value
            if (state.phase == "opening" || state.phase == "open") {
                controller.close(trace)
            } else trace.log("ignored", "reason=no_open_preview phase=${state.phase}")
            return
        }
        CameraPreviewController.cancelBsdSignal("gear_open")
        openPreview(position, "海康档位 $position", trace, liveCallback)
    }

    private fun openPreview(target: String, source: String, trace: CameraTrace, liveCallback: Boolean, bsdSignal: Boolean = false) {
        pendingOpen?.cancel()
        val controller = CameraPreviewController
        val mode = CameraPositionMapping.resolve(app, target)
        trace.log("mapping", "target=$target mode=${mode?.name} column=${mode?.column} row=${mode?.row}")
        if (mode == null) {
            controller.close(trace)
            val message = "请标定${CameraPositionMapping.positions[target] ?: target}摄像头"
            HikLog.w("$source，$message")
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
            return
        }
        pendingOpen = scope.launch {
            // 快速回正再转向时等旧页退出，后续档位或报警可替换正在等待的请求。
            if (controller.state.value.phase == "closing") {
                trace.log("wait_close", "mode=$mode")
                controller.state.first { it.phase != "closing" }
            }
            runCatching {
                controller.open(app, mode, source, fullscreen = true, trace = trace, bsdSignal = bsdSignal,
                    trialForNewPage = if (liveCallback) { token -> CameraPreviewDiagnosticTrial.bind(token) } else null)
            }.onFailure { HikLog.e("CameraTrace id=${trace.id} stage=open_failed $source", it) }
        }.also { job ->
            job.invokeOnCompletion { if (it is CancellationException) trace.log("cancelled", "target=$target") }
        }
    }

    fun stop() {
        registration.log("monitor_stop", "observer=detach")
        active = false
        scope.cancel()
        runCatching { HikRecordNotificationManager.getInstance().detachRecordNotificationObserver(listener) }
            .onSuccess { registration.log("monitor_detached", "accepted=$it") }
            .onFailure { HikLog.w("CameraTrace id=${registration.id} stage=detach_failed", it) }
    }

    companion object {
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
