package com.fuji.xiaoji.websocket

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.camera.CameraMode
import com.fuji.xiaoji.camera.CameraPreviewController
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.phone.IncomingCallSessionRegistry
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.web.WebActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** 主线程上的唯一业务执行适配器；等待可观察的设备结果，不把启动请求当成画面成功。 */
internal class AppCommandExecutor(context: Context) {
    private val app = context.applicationContext
    suspend fun execute(command: AppCommandProtocol.Command): String = withContext(Dispatchers.Main.immediate) {
        check(!com.fuji.foundation.update.RequiredUpdate.required.value) { "请先完成强制更新" }
        check(StartupPermissions.ready(app)) { "缺少启动权限" }
        when (command.type) {
            "call_up" -> {
                // 远程指令进入系统拨号盘，号码展示并由用户确认，不能把界面打开记为通话成功。
                app.startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", command.value, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "拨号盘已打开，等待用户拨出"
            }
            "open_app" -> {
                val intent = app.packageManager.getLaunchIntentForPackage(command.value)
                checkNotNull(intent) { "应用未安装或没有启动入口" }
                app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "应用启动请求已交给系统"
            }
            "open_h5" -> {
                WebActivity.start(app, command.value)
                "网页打开请求已交给系统"
            }
            "operate_camera" -> {
                if (command.operation == "close") {
                    CameraPreviewController.close()
                    withTimeout(7_000) { CameraPreviewController.state.first { it.phase in setOf("closed", "error") } }
                    "摄像头预览已关闭"
                } else {
                    val mode = when (command.value) {
                        "all" -> CameraMode.OVERVIEW
                        "left" -> mapped(BuildConfig.CAMERA_LEFT)
                        "right" -> mapped(BuildConfig.CAMERA_RIGHT)
                        "behind" -> mapped(BuildConfig.CAMERA_BEHIND)
                        else -> mapped(command.value)
                    }
                    CameraPreviewController.open(app, mode)
                    val result = withTimeout(12_000) {
                        CameraPreviewController.state.first { it.error != null || (it.visible && it.frameReady && it.mode == mode) }
                    }
                    check(result.error == null) { "摄像头未就绪：${result.error}" }
                    "摄像头画面已就绪"
                }
            }
            "rec_sound" -> VoiceController.controlRecording(command.value)
            "call_answer" -> IncomingCallSessionRegistry.execute(app, command.callSessionId, command.requestId)
            else -> error("不支持的执行入口")
        }
    }
    private fun mapped(value: String): CameraMode = CameraMode.entries.firstOrNull {
        it.name.equals(value, true)
    } ?: error("摄像头方位映射未配置")
}
