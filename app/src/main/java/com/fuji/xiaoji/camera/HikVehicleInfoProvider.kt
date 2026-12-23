package com.fuji.xiaoji.camera

import android.app.Application
import android.content.pm.PackageManager
import com.hikauto.sdk.record.bean.RecordVehicleInfo
import com.hikauto.sdk.record.manager.HikRecordEngineeringTruckManager
import com.hikauto.sdk.record.observer.HikRecordEngineeringTruckObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 只读车辆信息，与档位/告警回调独立；进程级查询，不持有页面或服务。 */
internal object HikVehicleInfoProvider {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(VehiclePlateState())
    val state = mutableState.asStateFlow()

    fun refresh(app: Application) {
        scope.launch {
            if (mutableState.value.querying) return@launch
            mutableState.value = mutableState.value.querying()
            val trace = CameraTrace()
            trace.log("plate_query_start", "source=record")
            try {
                withContext(Dispatchers.IO) {
                    app.packageManager.getPackageInfo(HikCameraInventory.RECORD_PACKAGE, 0)
                }
                // SDK 创建 Handler 时要求主线程，已初始化时重复 init 会被 SDK 忽略。
                HikRecordEngineeringTruckManager.init(app)
                val manager = HikRecordEngineeringTruckManager.getInstance()
                var attempt = 0
                val result = queryVehiclePlate { complete ->
                    val observer = object : HikRecordEngineeringTruckObserver() {
                        override fun onQueryRecordVehicleInfo(info: RecordVehicleInfo?) {
                            complete(VehiclePlateResult.fromNumber(info?.plateNumber))
                        }

                        override fun onFailure(code: Int) {
                            complete(VehiclePlateResult.Failed(code))
                        }
                    }
                    val accepted = withContext(Dispatchers.IO) {
                        manager.queryRecordVehicleInfo(observer)
                    }
                    trace.log("plate_query_submitted", "attempt=${++attempt} accepted=$accepted")
                    accepted
                }
                mutableState.value = mutableState.value.finish(result)
                // 仅记录结果状态和错误码，不记录车牌或整个车辆信息对象。
                trace.log("plate_query_result", "status=${mutableState.value.status}")
            } catch (cancelled: CancellationException) {
                mutableState.value = mutableState.value.failure("查询已取消")
                throw cancelled
            } catch (_: PackageManager.NameNotFoundException) {
                mutableState.value = mutableState.value.failure("未安装海康录像服务")
                trace.log("plate_query_unavailable", "reason=record_package_missing")
            } catch (error: Exception) {
                mutableState.value = mutableState.value.failure("查询异常（${error.javaClass.simpleName}）")
                trace.log("plate_query_exception", "type=${error.javaClass.simpleName}")
            } catch (error: LinkageError) {
                mutableState.value = mutableState.value.failure("海康 SDK 不兼容")
                trace.log("plate_query_exception", "type=${error.javaClass.simpleName}")
            }
        }
    }
}
