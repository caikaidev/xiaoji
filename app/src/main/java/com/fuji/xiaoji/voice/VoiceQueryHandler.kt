package com.fuji.xiaoji.voice

import timber.log.Timber

/**
 * 用户说完一句话后，识别出的文字交给这里处理（由 [com.fuji.xiaoji.websocket.ServerVoiceHandler] 交给服务器解析成指令）。
 * 实现此接口并赋给 [VoiceController.queryHandler]。
 */
fun interface VoiceQueryHandler {
    /** 唤醒后在 voice 线程通知；可提前恢复连接，但不得阻塞回应播报或听写。 */
    fun onWake() {}

    /**
     * 在 voice 线程回调，耗时操作请自行切线程。处理完调用一次 [respond]（任意线程），浮层显示回复并执行动作；
     * 浮层此时已被用户关掉则不执行动作。
     */
    fun onQuery(text: String, respond: (VoiceAnswer) -> Unit)

    /** 取消尚未完成的处理；实现方不得在取消后执行迟到响应。 */
    fun cancelPending() {}

    /** 用户主动取消还应撤回已接受但未完成的指令；自动收起只取消等待。 */
    fun cancelAccepted() { cancelPending() }

    companion object {
        /** 默认实现：只记日志，浮层保持显示识别结果。 */
        val LOG_ONLY = VoiceQueryHandler { text, respond ->
            Timber.i("Voice query: %s", text)
            respond(VoiceAnswer(""))
        }
    }
}

/**
 * 对一句话的回复。[text] 显示在浮层标题（为空时保持"我听到了"）；[action] 在 [actionDelayMs] 后于主线程执行，
 * 延迟期间用户关掉浮层就取消（用于打电话前留出反悔时间）。
 */
class VoiceAnswer(
    val text: String,
    val action: Runnable? = null,
    val actionDelayMs: Long = 0,
    /** 回复展示与动作执行前再次校验会话、配置和连接是否仍有效。 */
    val isValid: () -> Boolean = { true },
)

