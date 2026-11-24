package com.fuji.xiaoji.camera

import android.app.Application
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.hikauto.sdk.record.bean.BSDAlarmResponse
import com.hikauto.sdk.record.manager.HikRecordEngineeringTruckManager
import com.hikauto.sdk.record.manager.HikRecordNotificationManager
import com.hikauto.sdk.record.observer.HikRecordEngineeringTruckObserver
import com.hikauto.sdk.record.observer.HikRecordNotificationObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 随常驻服务订阅本机录像服务。所有页面操作及查询版本判定均在主线程执行。 */
internal class HikVehicleMonitor private constructor(private val app: Application) {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var active = true
    private var revision = 0L
    private var pendingOpen: Job? = null

    private val listener = object : HikRecordNotificationObserver() {
        override fun onGearChange(gear: String?) {
            val signal = GearSignal.fromCode(gear?.trim()?.toIntOrNull()) ?: return
            main.post {
                if (active) {
                    revision++
                    applyGear(signal)
                }
            }
        }

        override fun onBSDAlarm(alarm: BSDAlarmResponse?) {
            if (alarm == null) return
            val channel = alarm.chanNo
            val detail = alarm.detailType
            val target = BsdAlarmPreview.target(channel, detail, alarm.picName, alarm.videoName) ?: return
            main.post {
                if (active) {
                    revision++ // 已发出的档位查询不可覆盖刚到的报警。
                    val source = "BSD 报警 chanNo=$channel detailType=$detail"
                    HikLog.i("$source → $target")
                    openPreview(target, source)
                }
            }
        }

        override fun onServiceConnected() {
            main.post { if (active) queryGear() }
        }

        override fun onServiceDisConnected() {
            main.post { if (active) revision++ }
        }
    }

    private fun queryGear() {
        val request = ++revision
        val observer = object : HikRecordEngineeringTruckObserver() {
            override fun onQueryGearState(gear: Int) {
                main.post {
                    if (active && request == revision) GearSignal.fromCode(gear)?.let(::applyGear)
                }
            }

            override fun onFailure(code: Int) {
                HikLog.w("海康档位查询失败，错误码=$code")
            }
        }
        scope.launch {
            val accepted = withContext(Dispatchers.IO) {
                runCatching { HikRecordEngineeringTruckManager.getInstance().queryGearState(observer) }
                    .onFailure { HikLog.w("海康档位查询异常", it) }.getOrDefault(false)
            }
            if (!accepted && request == revision) HikLog.w("海康档位查询未受理")
        }
    }

    private fun applyGear(signal: GearSignal) {
        val position = signal.position
        if (position == null) {
            pendingOpen?.cancel()
            val controller = CameraPreviewController
            val state = controller.state.value
            if (state.phase == "opening" || state.phase == "open") {
                HikLog.i("海康前进或退出档位，关闭监控")
                controller.close()
            }
            return
        }
        openPreview(position, "海康档位 $position")
    }

    private fun openPreview(target: String, source: String) {
        pendingOpen?.cancel()
        val controller = CameraPreviewController
        val state = controller.state.value
        val mode = CameraPositionMapping.resolve(app, target)
        if (mode == null) {
            controller.close()
            val message = "请标定${CameraPositionMapping.positions[target] ?: target}摄像头"
            HikLog.w("$source，$message")
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
            return
        }
        if (controller.fullscreen && state.mode == mode && state.error == null &&
            (state.phase == "opening" || (state.phase == "open" && state.visible))) return

        pendingOpen = scope.launch {
            // 快速回正再转向时等旧页退出，后续档位或报警可替换正在等待的请求。
            controller.state.first { it.phase != "closing" }
            runCatching {
                HikLog.i("$source 打开 ${mode.name}")
                controller.open(app, mode, source, fullscreen = true)
            }.onFailure { HikLog.e("$source 打开监控失败", it) }
        }
    }

    fun stop() {
        active = false
        scope.cancel()
        runCatching { HikRecordNotificationManager.getInstance().detachRecordNotificationObserver(listener) }
            .onFailure { HikLog.w("注销海康档位和 BSD 报警监听失败", it) }
    }

    companion object {
        fun start(app: Application): HikVehicleMonitor? {
            return try {
                app.packageManager.getPackageInfo(HikCameraInventory.RECORD_PACKAGE, 0)
                HikRecordNotificationManager.init(app)
                HikRecordEngineeringTruckManager.init(app)
                val monitor = HikVehicleMonitor(app)
                if (HikRecordNotificationManager.getInstance().attachRecordNotificationObserver(monitor.listener)) {
                    HikLog.i("已注册海康档位和 BSD 报警监听")
                    monitor.queryGear()
                    monitor
                } else {
                    monitor.stop()
                    HikLog.w("海康档位和 BSD 报警监听未注册")
                    null
                }
            } catch (_: PackageManager.NameNotFoundException) {
                null
            } catch (e: Exception) {
                HikLog.w("海康档位和 BSD 报警监听启动失败", e)
                null
            } catch (e: LinkageError) {
                HikLog.w("海康档位 SDK 不兼容", e)
                null
            }
        }
    }
}
