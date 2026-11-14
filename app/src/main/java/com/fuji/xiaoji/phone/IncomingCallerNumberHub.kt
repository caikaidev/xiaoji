package com.fuji.xiaoji.phone

import android.os.SystemClock

/** 只在进程内传递本次来电号码，不持久化、不上报网络、不记录原始号码。 */
internal object IncomingCallerNumberHub {
    @Volatile var listener: ((String) -> Unit)? = null
    private var latestNumber: String? = null
    private var receivedAt = 0L

    @Synchronized fun publish(value: String) {
        if (value.isBlank()) return
        latestNumber = value
        receivedAt = SystemClock.elapsedRealtime()
        listener?.invoke(value)
    }

    @Synchronized fun recent(): String? =
        latestNumber?.takeIf { SystemClock.elapsedRealtime() - receivedAt < 3_000L }

    @Synchronized fun clear() {
        latestNumber = null
        receivedAt = 0L
    }
}
