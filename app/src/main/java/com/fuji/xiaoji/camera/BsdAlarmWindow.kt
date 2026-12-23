package com.fuji.xiaoji.camera

import java.util.concurrent.atomic.AtomicLong

/** SDK 线程只记接收时间，主线程负责开页、定时与结束。 */
internal class BsdAlarmWindow(
    private val now: () -> Long,
    private val schedule: (Runnable, Long) -> Unit,
    private val unschedule: (Runnable) -> Unit,
) {
    enum class Signal { FIRST, CONTINUING, STALE }
    companion object { const val SILENCE_MS = 5_000L }

    private val latestReceipt = AtomicLong(-1)
    var lastHandled = -1L
        private set
    private var pending: Runnable? = null

    fun received(at: Long) {
        latestReceipt.accumulateAndGet(at) { previous, next -> maxOf(previous, next) }
    }

    fun isQuiet(): Boolean = now() - latestReceipt.get() >= SILENCE_MS

    fun accept(at: Long, onQuiet: () -> Unit): Signal {
        if (at < lastHandled || now() - at >= SILENCE_MS) return Signal.STALE
        val continuing = pending != null && at - lastHandled < SILENCE_MS
        lastHandled = at
        if (continuing) return Signal.CONTINUING
        pending?.let(unschedule)
        val timer = object : Runnable {
            override fun run() {
                if (pending !== this) return
                // 回调可能已到达 SDK 线程，但其主线程消息还排在本定时器之后。
                val remaining = latestReceipt.get() + SILENCE_MS - now()
                if (remaining > 0) {
                    schedule(this, remaining)
                    return
                }
                onQuiet()
                if (pending !== this) return
                val renewed = latestReceipt.get() + SILENCE_MS - now()
                if (renewed > 0) schedule(this, renewed) else pending = null
            }
        }
        pending = timer
        schedule(timer, (at + SILENCE_MS - now()).coerceAtLeast(0))
        return Signal.FIRST
    }

    fun cancel() {
        pending?.let(unschedule)
        pending = null
        lastHandled = -1
    }
}
