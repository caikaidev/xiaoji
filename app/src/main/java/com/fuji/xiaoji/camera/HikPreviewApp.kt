package com.fuji.xiaoji.camera

import android.content.Context
import com.fuji.xiaoji.websocket.ExternalAppLauncher

/** 小集只提交海康应用的启动请求，通道选择、出帧和退出均由海康管理。 */
internal object HikPreviewApp {
    const val PACKAGE = "com.hikauto.preview"
    const val CLOSE_MESSAGE = "海康预览由外部应用管理，已忽略关闭请求"

    enum class Result(val message: String) {
        REQUESTED("海康预览启动请求已交给系统"),
        ALREADY_FOREGROUND("海康预览已在前台"),
        IGNORED("当前前台页面匹配忽略规则，已忽略摄像头预览指令"),
    }

    fun openForVehicle(context: Context, origin: PreviewLaunchOrigin, source: String, trace: CameraTrace): Result? =
        try {
            open(context, origin, source, trace)
        } catch (_: RuntimeException) {
            null // 启动异常已记入车辆事件日志，继续接收后续信号。
        }

    fun open(context: Context, origin: PreviewLaunchOrigin, source: String, trace: CameraTrace = CameraTrace()): Result {
        trace.log("external_open", "origin=$origin source=$source target=$PACKAGE")
        val decision = PreviewLaunchFilter.decision(context, origin, trace, "external_open", PACKAGE)
        if (decision == PreviewIgnoreDecision.IGNORE) return Result.IGNORED
        val explicitOpen = origin == PreviewLaunchOrigin.MANUAL || origin == PreviewLaunchOrigin.MESSAGE
        if (decision == PreviewIgnoreDecision.TARGET_FOREGROUND) {
            if (explicitOpen) HikVehicleMonitor.releaseBsdReturn()
            return Result.ALREADY_FOREGROUND
        }
        try {
            ExternalAppLauncher.open(context, PACKAGE, "$source cameraTrace=${trace.id}")
        } catch (e: RuntimeException) {
            HikLog.w("CameraTrace id=${trace.id} stage=external_launch_failed package=$PACKAGE origin=$origin", e)
            throw e
        }
        if (explicitOpen) HikVehicleMonitor.releaseBsdReturn()
        trace.log("external_launch_requested", "package=$PACKAGE origin=$origin")
        return Result.REQUESTED
    }
}
