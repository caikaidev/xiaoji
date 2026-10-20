package com.fuji.xiaoji.voice

import timber.log.Timber

/**
 * 用户说完一句话后，识别出的文字交给这里处理。
 * 后续接入服务端大模型（WebSocket）时，实现此接口并赋给 [VoiceController.queryHandler]。
 */
fun interface VoiceQueryHandler {
    /** 在 voice 线程回调，耗时操作请自行切线程。 */
    fun onQuery(text: String)

    companion object {
        /** 默认实现：只记日志，首页和浮层会展示识别结果。 */
        val LOG_ONLY = VoiceQueryHandler { text -> Timber.i("Voice query: %s", text) }
    }
}
