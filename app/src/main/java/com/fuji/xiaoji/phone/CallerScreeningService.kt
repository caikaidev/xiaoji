package com.fuji.xiaoji.phone

import android.app.role.RoleManager
import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import timber.log.Timber

/**
 * 需要用户主动授予 ROLE_CALL_SCREENING。只获取来电号码；始终明确允许系统电话正常响铃。
 * onScreenCall 在 5 秒内必须 respondToCall，不能等待联系人查询或 TTS。
 */
class CallerScreeningService : CallScreeningService() {
    override fun onScreenCall(details: Call.Details) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                details.callDirection == Call.Details.DIRECTION_INCOMING) {
                val handle = details.handle
                if (handle?.scheme == "tel") {
                    handle.schemeSpecificPart?.takeIf { it.isNotBlank() }?.let {
                        IncomingCallerNumberHub.publish(it)
                        Timber.i("Caller screening delivered a phone number (value hidden)")
                    }
                }
            }
        } catch (error: Exception) {
            Timber.w("Caller screening extraction failed: %s", error.javaClass.simpleName)
        } finally {
            // 本功能不是骚扰拦截，不主动阻止来电、静音或隐藏通知。
            respondToCall(details, CallResponse.Builder()
                .setDisallowCall(false).setRejectCall(false)
                .setSilenceCall(false).setSkipCallLog(false).setSkipNotification(false).build())
        }
    }
}
