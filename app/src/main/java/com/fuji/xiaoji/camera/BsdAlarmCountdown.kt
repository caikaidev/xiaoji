package com.fuji.xiaoji.camera

/** BSD 回调和页面操作都在主线程串行处理。 */
internal class BsdAlarmCountdown(
    private val schedule: (Runnable, Long) -> Unit,
    private val unschedule: (Runnable) -> Unit,
) {
    companion object {
        const val TIMEOUT_MS = 5_000L
    }

    private var pending: Runnable? = null

    fun renew(delayMs: Long = TIMEOUT_MS, onTimeout: () -> Unit) {
        cancel()
        val timeout = object : Runnable {
            override fun run() {
                if (pending !== this) return
                pending = null
                onTimeout()
            }
        }
        pending = timeout
        schedule(timeout, delayMs)
    }

    fun cancel() {
        val timeout = pending ?: return
        pending = null
        unschedule(timeout)
    }
}
