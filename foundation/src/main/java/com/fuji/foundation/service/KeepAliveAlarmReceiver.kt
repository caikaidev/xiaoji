package com.fuji.foundation.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class KeepAliveAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        KeepAlive.restoreIfNeeded(context, KeepAlive.SOURCE_ALARM)
        KeepAlive.scheduleNextAlarmIfActive(context)
    }
}
