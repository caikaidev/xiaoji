package com.fuji.xiaoji.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.fuji.foundation.log.FileLoggingTree
import org.json.JSONObject
import timber.log.Timber
import java.util.UUID

/** 最近一次来电的状态和最终听写；原文使用独立的本机文件日志。 */
object CellularCallDiagnostics {
    private data class Recognition(val text: String, val matched: Boolean)
    private data class CallResult(val id: String, val recognition: Recognition? = null)

    @Volatile private var latestCall: CallResult? = null
    private var activeCallId: String? = null
    private var localLog: FileLoggingTree? = null

    @Volatile var monitor = "未注册"
    @Volatile var callState = "IDLE"
        private set
    @Volatile var stage = "尚无来电"
        set(value) {
            field = value
            trace("stage", value)
        }
    @Volatile var caller = "尚未查询"
        set(value) {
            field = value
            trace("caller", value)
        }
    @Volatile var answer = "尚未接听"
        set(value) {
            field = value
            trace("answer", value)
        }

    fun beginCall() {
        val id = UUID.randomUUID().toString().take(8)
        activeCallId = id
        latestCall = CallResult(id)
        answer = "等待接听"
    }

    fun finishCall() {
        activeCallId = null
    }

    internal fun trace(event: String, value: String) {
        Timber.tag("CellularCallDiag").i("call=%s event=%s value=%s", activeCallId ?: "-", event, value)
    }

    internal fun recordRecognition(context: Context, text: String, matched: Boolean) {
        val id = activeCallId ?: return
        latestCall = CallResult(id, Recognition(text, matched))
        trace("iat_final", "matched=$matched")
        runCatching {
            recognitionLog(context).i("call=%s event=iat_final matched=%s text=%s", id, matched, JSONObject.quote(text))
        }.onFailure { trace("transcript_log_failed", it.javaClass.simpleName) }
    }

    @Synchronized
    internal fun recognitionLog(context: Context): FileLoggingTree =
        localLog ?: FileLoggingTree(context.applicationContext, "xiaoji-call-transcript").also { localLog = it }

    fun state(value: Int) {
        callState = when (value) {
            TelephonyManager.CALL_STATE_RINGING -> "RINGING"
            TelephonyManager.CALL_STATE_OFFHOOK -> "OFFHOOK"
            TelephonyManager.CALL_STATE_IDLE -> "IDLE"
            else -> "UNKNOWN"
        }
        trace("call_state", callState)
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
        val call = latestCall
        appendLine("最近来电编号：${call?.id ?: "暂无"}")
        appendLine("来电身份：$caller")
        appendLine("语音阶段：$stage")
        val final = call?.recognition
        appendLine("最终识别：${final?.text?.ifBlank { "（空结果）" } ?: "暂无结果"}")
        appendLine("口令判定：${if (final == null) "待识别" else if (final.matched) "命中" else "未命中"}")
        append("接听结果：$answer")
    }
}
