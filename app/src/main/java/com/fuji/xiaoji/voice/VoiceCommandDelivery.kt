package com.fuji.xiaoji.voice

import java.util.UUID

/** 单轮交付状态机：只重等未投递指令，已投递指令永不自动重放。调用方在主线程串行访问。 */
class VoiceCommandDelivery(private val now: () -> Long) {
    data class Command(val id: String, val text: String, val round: Int, val deadline: Long, var sent: Boolean = false)
    private var callback: ((String?) -> Unit)? = null
    var current: Command? = null
        private set

    fun offer(text: String, round: Int, complete: (String?) -> Unit): Command {
        fail("SUPERSEDED")
        return Command(UUID.randomUUID().toString(), text, round, now() + 15_000).also {
            current = it
            callback = complete
        }
    }

    fun take(): Command? {
        tick()
        return current?.takeUnless { it.sent }?.also { it.sent = true }
    }

    /** 回执只消费一次；超时、取消、旧轮次回执不能再触发动作。 */
    fun accept(id: String): Boolean {
        tick()
        if (current?.id != id || current?.sent != true) return false
        current = null
        callback = null
        return true
    }

    fun fail(code: String) {
        val reply = callback
        current = null
        callback = null
        reply?.invoke(code)
    }

    fun pageLost() { if (current?.sent == true) fail("PAGE_UNLOADED") }
    fun cancelOtherRound(round: Int?) { if (current != null && current?.round != round) fail("CANCELLED") }
    fun tick() { if (current?.let { now() >= it.deadline } == true) fail("TIMEOUT") }
}
