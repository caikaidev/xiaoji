package com.fuji.xiaoji.websocket

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import com.fuji.xiaoji.camera.CameraPositionMapping
import com.fuji.xiaoji.camera.HikLog
import com.fuji.xiaoji.camera.CameraPreviewController
import com.fuji.xiaoji.permission.StartupPermissions
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.web.WebActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber

/** 主线程上的唯一业务执行适配器；等待可观察的设备结果，不把启动请求当成画面成功。 */
internal class AppCommandExecutor(context: Context) {
    private val app = context.applicationContext
    suspend fun execute(command: AppCommandProtocol.Command, source: String, simulated: Boolean = false): String = withContext(Dispatchers.Main.immediate) {
        check(!com.fuji.foundation.update.RequiredUpdate.required.value) { "请先完成强制更新" }
        check(StartupPermissions.ready(app)) { "缺少启动权限" }
        when (command.type) {
            "call_up" -> {
                val telecom = checkNotNull(app.getSystemService(TelecomManager::class.java)) {
                    Timber.tag("DialDiag").w("source=telecom event=service_missing")
                    "系统电话服务不可用"
                }
                if (ContextCompat.checkSelfPermission(app, Manifest.permission.CALL_PHONE)
                    != PackageManager.PERMISSION_GRANTED) {
                    Timber.tag("DialDiag").w("source=telecom event=permission_missing")
                    error("缺少拨打电话权限")
                }
                // 提交拨打请求，由系统选择电话账户和处理后续通话状态。
                Timber.tag("DialDiag").i("source=telecom event=placing_call cellular=%s",
                    app.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY))
                try {
                    telecom.placeCall(Uri.fromParts("tel", command.value, null), Bundle())
                } catch (_: SecurityException) {
                    Timber.tag("DialDiag").w("source=telecom event=security_rejected")
                    error("系统拒绝拨打电话请求")
                } catch (failure: RuntimeException) {
                    Timber.tag("DialDiag").w("source=telecom event=api_failed error=%s", failure.javaClass.simpleName)
                    error("系统拨打电话请求失败")
                }
                "拨打请求已交给系统"
            }
            "open_app" -> {
                ExternalAppLauncher.open(app, command.value, source)
                "应用启动请求已交给系统"
            }
            "open_h5" -> {
                WebActivity.start(app, command.value)
                "网页打开请求已交给系统"
            }
            "operate_camera" -> {
                if (command.operation == "close") {
                    HikLog.i("[$source] 执行 operate_camera close")
                    CameraPreviewController.close()
                    withTimeout(7_000) { CameraPreviewController.state.first { it.phase in setOf("closed", "error") } }
                    "摄像头预览已关闭"
                } else {
                    val mode = checkNotNull(CameraPositionMapping.resolve(app, command.value)) {
                        "摄像头方位未标定：${command.value}"
                    }
                    HikLog.i("[$source] 执行 operate_camera open/${command.value} → ${mode.name}")
                    val opened = CameraPreviewController.openFromMessage(
                        app, mode, source, if (simulated) "mock_ws" else "ws",
                    )
                    // 被规则忽略是正常执行结果，不等待不存在的预览首帧。
                    if (!opened) return@withContext "当前前台页面匹配忽略规则，已忽略摄像头预览指令"
                    val result = withTimeout(12_000) {
                        CameraPreviewController.state.first { it.error != null || (it.visible && it.frameReady && it.mode == mode) }
                    }
                    check(result.error == null) { "摄像头未就绪：${result.error}" }
                    "摄像头画面已就绪"
                }
            }
            "rec_sound" -> VoiceController.controlRecording(command.value)
            else -> error("不支持的执行入口")
        }
    }
}
