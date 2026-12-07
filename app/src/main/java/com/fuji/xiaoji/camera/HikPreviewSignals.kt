package com.fuji.xiaoji.camera

/** 同一转向或连续报警只触发一次外部启动；用户可以在信号持续期间语音返回小集。 */
internal class HikPreviewSignals {
    private var lastGear: GearSignal? = null
    private var lastAlarmAt: Long? = null

    fun onGear(signal: GearSignal): Boolean {
        val changed = signal != lastGear
        lastGear = signal
        return changed && (signal == GearSignal.LEFT || signal == GearSignal.RIGHT)
    }

    fun onAlarm(receivedAt: Long): Boolean {
        val previous = lastAlarmAt
        if (previous != null && receivedAt < previous) return false
        lastAlarmAt = receivedAt
        return previous == null || receivedAt - previous >= 5_000L
    }
}
