package com.fuji.xiaoji.camera

import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** 一次输入或 SDK 注册的关联号；跨线程沿用同一实例，耗时使用单调时钟。 */
internal class CameraTrace {
    val id = "$process-${sequence.incrementAndGet()}"
    private val started = SystemClock.elapsedRealtime()

    fun log(stage: String, details: String) {
        HikLog.i("CameraTrace id=$id stage=$stage elapsedMs=${SystemClock.elapsedRealtime() - started} $details")
    }

    companion object {
        private val process = UUID.randomUUID().toString().take(8)
        private val sequence = AtomicLong()
    }
}
