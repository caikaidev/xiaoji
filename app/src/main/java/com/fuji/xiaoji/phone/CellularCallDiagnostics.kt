package com.fuji.xiaoji.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/** 仅保存最近的技术状态，不保留来电号码、联系人姓名或语音原文。 */
object CellularCallDiagnostics {
    @Volatile var monitor = "未注册"
    @Volatile var callState = "IDLE"
    @Volatile var stage = "尚无来电"
    @Volatile var caller = "尚未查询"
    @Volatile var answer = "尚未接听"

    fun state(value: Int) {
        callState = when (value) {
            TelephonyManager.CALL_STATE_RINGING -> "RINGING"
            TelephonyManager.CALL_STATE_OFFHOOK -> "OFFHOOK"
            TelephonyManager.CALL_STATE_IDLE -> "IDLE"
            else -> "UNKNOWN"
        }
    }

    fun snapshot(context: Context) = buildString {
        fun granted(permission: String) =
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        appendLine("【来电语音接听】")
        appendLine("读取电话状态：${granted(Manifest.permission.READ_PHONE_STATE)}")
        appendLine("接听电话：${granted(Manifest.permission.ANSWER_PHONE_CALLS)}")
        appendLine("读取来电号码：${granted(Manifest.permission.READ_CALL_LOG)}")
        appendLine("读取联系人：${granted(Manifest.permission.READ_CONTACTS)}")
        appendLine("电话监听：$monitor，通话状态：$callState")
        appendLine("来电身份：$caller")
        appendLine("语音阶段：$stage")
        append("接听结果：$answer")
    }
}
