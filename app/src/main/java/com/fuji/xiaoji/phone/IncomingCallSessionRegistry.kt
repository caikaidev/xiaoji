package com.fuji.xiaoji.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import java.util.UUID
import timber.log.Timber

/** 来电动作需要当前 callSessionId + requestId 和本地明确同意；不存储电话号码。 */
object IncomingCallSessionRegistry {
    private data class Session(val id: String, val at: Long, var requestId: String? = null,
        var consent: Boolean = false, var consumed: Boolean = false)
    private var current: Session? = null

    @Synchronized fun open(): String = UUID.randomUUID().toString().also {
        current = Session(it, SystemClock.elapsedRealtime())
    }
    @Synchronized fun close() { current = null }
    @Synchronized fun attachRequest(callId: String, requestId: String, spoken: String): Boolean {
        val item = current ?: return false
        if (item.id != callId || item.consumed || expired(item)) return false
        item.requestId = requestId
        item.consent = PhoneAnswerCommand.matches(spoken)
        return true
    }
    @Synchronized fun cancelRequest() {
        current?.apply { requestId = null; consent = false; consumed = true }
    }

    /** WS 下行再验证，防止服务器任意指令、重放、另一轮电话或用户未同意时接听。 */
    @Suppress("DEPRECATION")
    @Synchronized fun execute(context: Context, callId: String, requestId: String?): String {
        val item = current ?: error("当前无有效来电")
        check(requestId != null && item.id == callId && item.requestId == requestId) { "指令未绑定当前来电" }
        check(item.consent && !item.consumed && !expired(item)) { "未获得当前来电接听意图" }
        check(ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS)
            == PackageManager.PERMISSION_GRANTED) { "缺少接听电话权限" }
        check(context.getSystemService(TelephonyManager::class.java)?.callState
            == TelephonyManager.CALL_STATE_RINGING) { "电话已不处于响铃状态" }
        val telecom = context.getSystemService(TelecomManager::class.java)
        checkNotNull(telecom) { "TelecomManager 不可用" }
        item.consumed = true
        telecom.acceptRingingCall()
        Timber.i("Incoming call answer dispatched by correlated WS command")
        return "已发起接听请求，等待 OFFHOOK 确认"
    }
    private fun expired(item: Session) = SystemClock.elapsedRealtime() - item.at > 45_000L
}
