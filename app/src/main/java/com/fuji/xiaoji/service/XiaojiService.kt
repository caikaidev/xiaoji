package com.fuji.xiaoji.service

import android.app.Notification
import com.fuji.foundation.service.KeepAliveNotification
import com.fuji.foundation.service.KeepAliveService
import com.fuji.xiaoji.R
import timber.log.Timber

/**
 * 小集常驻前台服务。业务逻辑后续在 [onKeepAliveStart] 中接入。
 */
class XiaojiService : KeepAliveService() {

    override fun buildNotification(): Notification =
        KeepAliveNotification.build(
            this,
            title = getString(R.string.app_name),
            text = getString(R.string.service_notification_body),
            smallIcon = R.drawable.ic_notification,
        )

    override fun onKeepAliveStart(source: String?) {
        Timber.d("XiaojiService running (source=%s)", source)
    }
}
