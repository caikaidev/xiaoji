package com.fuji.xiaoji.service

/** 开机恢复的纯逻辑；只有真实开机来源能创建自动尝试，巡检只能续接已有记录。 */
internal class BootVoiceRecoveryPolicy(
    private val bootCount: Int,
    pendingBoot: Int = -1,
    attemptedBoot: Int = -1,
) {
    enum class Phase { IDLE, WAITING_UNLOCK, OPENING_HOME, WAITING_AUDIO, FALLBACK, COMPLETE }
    enum class Action { NONE, WAIT, OPEN_HOME, SHOW_PROMPT, RECOVERED, CANCELLED }

    data class Snapshot(
        val nowMillis: Long,
        val active: Boolean,
        val restoreEnabled: Boolean,
        val permissionsReady: Boolean,
        val interactive: Boolean,
        val locked: Boolean,
        val needsMicrophone: Boolean,
        val remoteHome: Boolean = false,
        val voiceReady: Boolean,
        val voiceFailed: Boolean,
    )

    var pendingBoot: Int = pendingBoot
        private set
    var attemptedBoot: Int = attemptedBoot
        private set
    var phase: Phase = when {
        bootCount < 0 || pendingBoot != bootCount -> Phase.IDLE
        attemptedBoot == bootCount -> Phase.FALLBACK
        else -> Phase.WAITING_UNLOCK
    }
        private set
    var deadlineMillis: Long? = null
        private set

    val monitoring: Boolean
        get() = phase !in setOf(Phase.IDLE, Phase.COMPLETE)

    fun onServiceStarted(fromBoot: Boolean) {
        if (fromBoot && bootCount >= 0 && phase == Phase.IDLE && attemptedBoot != bootCount) {
            pendingBoot = bootCount
            phase = Phase.WAITING_UNLOCK
        }
    }

    /** Activity 真正恢复到前台后，继续等录音首帧和唤醒会话，不能提前判定成功。 */
    fun onActivityResumed(nowMillis: Long) {
        if (phase == Phase.WAITING_UNLOCK || phase == Phase.OPENING_HOME || phase == Phase.FALLBACK) {
            attemptedBoot = bootCount
            phase = Phase.WAITING_AUDIO
            deadlineMillis = nowMillis + AUDIO_TIMEOUT_MS
        }
    }

    fun onLaunchFailed() {
        if (monitoring) {
            attemptedBoot = bootCount
            phase = Phase.FALLBACK
            deadlineMillis = null
        }
    }

    fun cancel() {
        // 停用后迟到的开机/Activity 回调不能重新武装；下次真实开机再获得自动机会。
        if (bootCount >= 0 && monitoring) attemptedBoot = bootCount
        pendingBoot = -1
        phase = Phase.IDLE
        deadlineMillis = null
    }

    fun next(snapshot: Snapshot): Action {
        if (!monitoring) return Action.NONE
        if (!snapshot.active || !snapshot.restoreEnabled || !snapshot.permissionsReady) {
            cancel()
            return Action.CANCELLED
        }
        if (snapshot.voiceReady) {
            pendingBoot = -1
            phase = Phase.COMPLETE
            deadlineMillis = null
            return Action.RECOVERED
        }
        if (snapshot.voiceFailed || deadlineMillis?.let { snapshot.nowMillis >= it } == true) {
            onLaunchFailed()
        }
        if (phase == Phase.FALLBACK) {
            return if (snapshot.interactive && !snapshot.locked) Action.SHOW_PROMPT else Action.WAIT
        }
        if (phase == Phase.WAITING_UNLOCK && snapshot.needsMicrophone &&
            snapshot.interactive && !snapshot.locked
        ) {
            if (snapshot.remoteHome) {
                // 远程首页需要用户主动打开，复用手动恢复提示。
                onLaunchFailed()
                return Action.SHOW_PROMPT
            }
            // 调用方必须先持久化这次认领，再执行 startActivity，防止进程重建重复抢前台。
            attemptedBoot = bootCount
            phase = Phase.OPENING_HOME
            deadlineMillis = snapshot.nowMillis + HOME_TIMEOUT_MS
            return Action.OPEN_HOME
        }
        return Action.WAIT
    }

    companion object {
        const val HOME_TIMEOUT_MS = 5_000L
        const val AUDIO_TIMEOUT_MS = 20_000L
        const val EXTRA_AUTOMATIC_BOOT_RECOVERY = "com.fuji.xiaoji.extra.AUTOMATIC_BOOT_RECOVERY"
    }
}
