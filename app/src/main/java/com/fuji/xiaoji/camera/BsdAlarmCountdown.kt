package com.fuji.xiaoji.camera

/** 主线程上只保留一个计时任务。等待窗口和真正展示四画面使用不同的期限。 */
internal class BsdAlarmCountdown(
    private val schedule: (Runnable, Long) -> Unit,
    private val unschedule: (Runnable) -> Unit,
) {
    enum class Phase(val durationMs: Long) {
        WAITING_FOR_PICTURE(30_000L),
        SHOWING_PICTURE(5_000L),
    }

    private var phase: Phase? = null
    private var pending: Runnable? = null

    fun update(next: Phase, newSignal: Boolean, allowUpdate: Boolean = true, onTimeout: (Phase) -> Unit): Boolean {
        // 被前台页面规则丢弃的回调不能新建、续期或改写已有的清理期限。
        if (!allowUpdate) return false
        if (phase == next && !(newSignal && next == Phase.SHOWING_PICTURE)) return false
        cancel()
        phase = next
        val task = object : Runnable {
            override fun run() {
                if (pending !== this) return
                pending = null
                phase = null
                onTimeout(next)
            }
        }
        pending = task
        schedule(task, next.durationMs)
        return true
    }

    fun cancel() {
        pending?.let(unschedule)
        pending = null
        phase = null
    }
}
