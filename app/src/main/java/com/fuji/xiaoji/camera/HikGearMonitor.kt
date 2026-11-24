package com.fuji.xiaoji.camera

import android.app.Application
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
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
internal class HikGearMonitor private constructor(private val app: Application) {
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
        pendingOpen?.cancel()
        val controller = CameraPreviewController
        val state = controller.state.value
        val position = signal.position
        if (position == null) {
            if (state.phase == "opening" || state.phase == "open") {
                HikLog.i("海康前进或退出档位，关闭监控")
                controller.close()
            }
            return
        }
        val mode = CameraPositionMapping.resolve(app, position)
        if (mode == null) {
            controller.close()
            val message = "请标定${CameraPositionMapping.positions[position]}摄像头"
            HikLog.w("海康档位 $position，$message")
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
            return
        }
        if (controller.fullscreen && state.mode == mode && state.error == null &&
            (state.phase == "opening" || (state.phase == "open" && state.visible))) return

        pendingOpen = scope.launch {
            // 快速回正再转向时等旧页退出，后续档位可取消正在等待的请求。
            controller.state.first { it.phase != "closing" }
            runCatching {
                HikLog.i("海康档位打开 $position → ${mode.name}")
                controller.open(app, mode, "海康档位 $position", fullscreen = true)
            }.onFailure { HikLog.e("档位 $position 打开监控失败", it) }
        }
    }

    fun stop() {
        active = false
        scope.cancel()
        runCatching { HikRecordNotificationManager.getInstance().detachRecordNotificationObserver(listener) }
            .onFailure { HikLog.w("注销海康档位监听失败", it) }
    }

    companion object {
        fun start(app: Application): HikGearMonitor? {
            return try {
                app.packageManager.getPackageInfo(HikCameraInventory.RECORD_PACKAGE, 0)
                HikRecordNotificationManager.init(app)
                HikRecordEngineeringTruckManager.init(app)
                val monitor = HikGearMonitor(app)
                if (HikRecordNotificationManager.getInstance().attachRecordNotificationObserver(monitor.listener)) {
                    HikLog.i("已注册海康档位监听")
                    monitor.queryGear()
                    monitor
                } else {
                    monitor.stop()
                    HikLog.w("海康档位监听未注册")
                    null
                }
            } catch (_: PackageManager.NameNotFoundException) {
                null
            } catch (e: Exception) {
                HikLog.w("海康档位监听启动失败", e)
                null
            } catch (e: LinkageError) {
                HikLog.w("海康档位 SDK 不兼容", e)
                null
            }
        }
    }
}
