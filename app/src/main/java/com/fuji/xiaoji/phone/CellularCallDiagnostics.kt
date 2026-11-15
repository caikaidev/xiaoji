package com.fuji.xiaoji.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/** 最小诊断状态：没有号码、联系人或通话音频数据。 */
object CellularCallDiagnostics {
    @Volatile var monitor = "尚未注册"
    @Volatile var callState = "尚未接到状态"
    @Volatile var popup = "尚未显示"
    @Volatile var answer = "尚未点击"
    @Volatile var callerMatch = "尚未识别"
    @Volatile var probe = "尚未测试"
    @Volatile var speaker = "尚未测试免提（不依赖网络）"
    /** 挂断时撤销路由不会覆盖这项，便于通话结束后追查原始请求与路由结果。 */
    @Volatile var lastSpeakerTest = "尚未进行免提测试"

    fun speakerSnapshot(): String = buildString {
        appendLine("通话免提诊断（不包含联系人、电话号码或语音识别原文）")
        appendLine("最近一次测试：$lastSpeakerTest")
        append("当前路由操作：$speaker")
    }

    fun state(value: Int) {
        callState = when (value) {
            TelephonyManager.CALL_STATE_RINGING -> "RINGING（正在响铃）"
            TelephonyManager.CALL_STATE_OFFHOOK -> "OFFHOOK（通话非空闲）"
            TelephonyManager.CALL_STATE_IDLE -> "IDLE（空闲）"
            else -> "UNKNOWN($value)"
        }
    }
    fun snapshot(context: Context): String = buildString {
        fun granted(name: String) = ContextCompat.checkSelfPermission(context, name) == PackageManager.PERMISSION_GRANTED
        appendLine("【本机来电人工验证】")
        appendLine("READ_PHONE_STATE: ${granted(Manifest.permission.READ_PHONE_STATE)}")
        appendLine("ANSWER_PHONE_CALLS: ${granted(Manifest.permission.ANSWER_PHONE_CALLS)}")
        appendLine("悬浮窗可用: ${Settings.canDrawOverlays(context)}")
        appendLine("监听：$monitor")
        appendLine("来电状态：$callState")
        appendLine("来电识别：$callerMatch")
        appendLine("弹框：$popup")
        appendLine("接听：$answer")
        appendLine("麦克风/讯飞：$probe")
        append("免提路由：$speaker")
    }
}
