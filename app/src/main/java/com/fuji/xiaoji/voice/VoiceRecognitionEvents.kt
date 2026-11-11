package com.fuji.xiaoji.voice

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.UUID

/** 语音识别事件只供 H5 观察；本阶段仍由原生处理，不能在 H5 再执行一遍。 */
object VoiceRecognitionEvents {
    data class Recognition(val id: String, val text: String, val atMillis: Long)
    private val mutableEvents = MutableSharedFlow<Recognition>(extraBufferCapacity = 16)
    val events = mutableEvents.asSharedFlow()
    @Volatile var latest: Recognition? = null
        private set

    fun forwardingTo(delegate: VoiceQueryHandler) = object : VoiceQueryHandler {
        override fun onWake() = delegate.onWake()

        override fun cancelPending() = delegate.cancelPending()

        override fun cancelAccepted() = delegate.cancelAccepted()

        override fun onQuery(text: String, respond: (VoiceAnswer) -> Unit) {
            val event = Recognition(UUID.randomUUID().toString(), text, System.currentTimeMillis())
            latest = event
            mutableEvents.tryEmit(event)
            // 不等待 WebView，不因事件队列拥塞影响原有后台语音处理。
            delegate.onQuery(text, respond)
        }
    }
}

