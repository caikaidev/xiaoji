package com.fuji.foundation.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import timber.log.Timber

/**
 * 开机 / 应用升级后恢复常驻服务。
 * 仅当用户上次启动后未主动停止，且 [KeepAlive.isRestoreOnBootEnabled] 为 true 时生效。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val source = when (action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> KeepAlive.SOURCE_PACKAGE_REPLACED
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON" -> KeepAlive.SOURCE_BOOT
            else -> return
        }
        Timber.i("BootReceiver: %s", action)
        if (!KeepAlive.isRestoreOnBootEnabled(context)) {
            Timber.d("Restore on boot disabled")
            return
        }
        KeepAlive.restoreIfNeeded(context, source)
    }
}
