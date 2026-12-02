package com.fuji.xiaoji.camera

import android.content.Context
import android.os.SystemClock
import com.fuji.foundation.update.DeviceIds
import com.fuji.xiaoji.websocket.AppCommandExecutor
import com.fuji.xiaoji.websocket.AppCommandProtocol
import com.fuji.xiaoji.websocket.DownlinkDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

/** 仅由现场测试页创建。即使预览关闭，发起指令的测试页仍可收到最终结果。 */
internal class CameraCommandProbe(private val app: Context, private val scope: CoroutineScope) {
    data class Action(val label: String, val camera: String?)
    companion object {
        var active: CameraCommandProbe? = null
        val actions = listOf(Action("总览", "all"), Action("左转", "left"), Action("右转", "right"),
            Action("倒车", "behind"), Action("视频 1 · 左上", "ch1"), Action("视频 2 · 右上", "ch2"),
            Action("视频 3 · 左下", "ch3"), Action("视频 4 · 右下", "ch4"), Action("关闭预览", null))
    }

    private val executor = AppCommandExecutor(app)
    private val round = java.util.UUID.randomUUID().toString().take(8)
    val evidence = CameraTestEvidence(app, round)
    private var sequence = 0
    private val mutableResult = MutableStateFlow("等待模拟指令")
    val result = mutableResult.asStateFlow()
    var busy = false
        private set
    var trace = "本地模拟/$round"
        private set

    fun submit(action: Action) {
        if (busy) return
        busy = true
        val id = "$round-${++sequence}"
        trace = "本地模拟/$id"
        val started = SystemClock.elapsedRealtime()
        val operation = if (action.camera == null) "close" else "open"
        val now = System.currentTimeMillis()
        val device = DeviceIds.androidId(app)
        val data = JSONObject().put("cmdType", "operate_camera").put("type", "app")
            .put("operateType", operation).put("camera", action.camera ?: "all")
            .put("messageId", id).put("equipCode", device).put("timestamp", now)
        val text = JSONObject().put("code", 0).put("data", data).toString()
        val receipt = DownlinkDiagnostics.receive(text, true, 0L).getLong("id")
        fun record(stage: String) {
            mutableResult.value = "${action.label} · $stage"
            HikLog.i("[$trace] receipt=$receipt $operation/${action.camera ?: "all"} $stage 耗时=${SystemClock.elapsedRealtime() - started}ms")
        }
        record("收到模拟报文")
        scope.launch {
            var success = false
            try {
                val command = AppCommandProtocol.parse(text, device, System.currentTimeMillis())
                record("协议校验通过，开始执行")
                val outcome = executor.execute(command, trace, simulated = true)
                success = true
                record(outcome)
            } catch (timeout: TimeoutCancellationException) {
                record("等待设备超时 phase=${CameraPreviewController.state.value.phase} | ${HikCameraSource.statsLine()}")
            } catch (cancelled: CancellationException) {
                record("测试取消")
                throw cancelled
            } catch (e: Exception) {
                record("失败 · ${e.message ?: e.javaClass.simpleName}")
            } finally {
                busy = false
                DownlinkDiagnostics.playback(receipt, mutableResult.value, success)
            }
        }
    }
}
