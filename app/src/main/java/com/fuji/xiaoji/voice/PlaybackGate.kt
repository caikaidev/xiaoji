package com.fuji.xiaoji.voice

/** 由语音线程持有；播放令牌防止旧播放结束时释放新播放的占用。 */
internal class PlaybackGate {
    private var owner: Long? = null
    val busy get() = owner != null
    fun acquire(token: Long, state: VoiceStateMachine.State): Boolean {
        if (busy || state is VoiceStateMachine.State.Listening || state is VoiceStateMachine.State.Replying) return false
        owner = token
        return true
    }
    fun release(token: Long): Boolean {
        if (owner != token) return false
        owner = null
        return true
    }
    fun clear() { owner = null }
}
