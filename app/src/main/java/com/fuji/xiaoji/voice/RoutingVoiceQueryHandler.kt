package com.fuji.xiaoji.voice

/** 每轮只选择一个处理方；服务端失败不会再次把同一句话发给 Gemini。 */
class RoutingVoiceQueryHandler(
    private val hasServerAddress: () -> Boolean,
    private val server: VoiceQueryHandler,
    private val fallback: VoiceQueryHandler,
) : VoiceQueryHandler {
    override fun onQuery(text: String, respond: (VoiceAnswer) -> Unit) {
        cancelPending()
        if (hasServerAddress()) server.onQuery(text, respond) else fallback.onQuery(text, respond)
    }

    override fun cancelPending() {
        server.cancelPending()
        fallback.cancelPending()
    }
}
