package com.fuji.xiaoji.voice

/**
 * 语音交互状态机（纯逻辑）：等待唤醒 → 唤醒 → 听一句指令 → 回到等待唤醒。
 *
 * 只描述"收到什么事件后该做什么"，不碰 SDK 和线程；由 [VoiceController] 执行返回的动作。
 * 每次会话带递增的 [Listening.session]，迟到的超时 / 结果（属于已结束的会话）会被忽略。
 */
class VoiceStateMachine {

    sealed class State {
        /** SDK 未就绪（未授权、资源未准备、缺权限等）。 */
        object Stopped : State()
        object WaitingWake : State()
        data class Listening(val session: Int) : State()
    }

    sealed class Event {
        /** SDK 就绪（或从错误中恢复），开始等待唤醒。 */
        object Ready : Event()
        object Wake : Event()
        data class Recognized(val session: Int, val text: String) : Event()
        /** 本次会话结束但没有结果（VAD 结束、无匹配）。 */
        data class NoResult(val session: Int) : Event()
        data class Timeout(val session: Int) : Event()
        data class Error(val message: String) : Event()
        object Stop : Event()
    }

    sealed class Action {
        object StartWake : Action()
        object StopWake : Action()
        /** 开始听指令，[timeoutMs] 后若仍在该会话则投递 [Event.Timeout]。 */
        data class StartListen(val session: Int, val timeoutMs: Long) : Action()
        object StopListen : Action()
        /** 唤醒反馈：把 App 拉到前台并提示音。 */
        object WakeFeedback : Action()
        data class Deliver(val text: String) : Action()
        data class ReportError(val message: String) : Action()
    }

    var state: State = State.Stopped
        private set

    private var nextSession = 1

    fun handle(event: Event, listenTimeoutMs: Long = DEFAULT_LISTEN_TIMEOUT_MS): List<Action> {
        val current = state
        return when (event) {
            Event.Ready -> when (current) {
                State.Stopped -> {
                    state = State.WaitingWake
                    listOf(Action.StartWake)
                }
                else -> emptyList()
            }

            Event.Wake -> when (current) {
                State.WaitingWake -> {
                    val session = nextSession++
                    state = State.Listening(session)
                    listOf(Action.StopWake, Action.WakeFeedback, Action.StartListen(session, listenTimeoutMs))
                }
                else -> emptyList()
            }

            is Event.Recognized -> endListening(current, event.session) { listOf(Action.Deliver(event.text)) }
            is Event.NoResult -> endListening(current, event.session) { emptyList() }
            is Event.Timeout -> endListening(current, event.session) { emptyList() }

            is Event.Error -> {
                val actions = mutableListOf<Action>()
                when (current) {
                    is State.Listening -> actions += Action.StopListen
                    State.WaitingWake -> actions += Action.StopWake
                    State.Stopped -> Unit
                }
                state = State.Stopped
                actions += Action.ReportError(event.message)
                actions
            }

            Event.Stop -> {
                val actions = when (current) {
                    is State.Listening -> listOf(Action.StopListen)
                    State.WaitingWake -> listOf(Action.StopWake)
                    State.Stopped -> emptyList()
                }
                state = State.Stopped
                actions
            }
        }
    }

    private inline fun endListening(current: State, session: Int, extra: () -> List<Action>): List<Action> {
        if (current !is State.Listening || current.session != session) return emptyList()
        state = State.WaitingWake
        return listOf(Action.StopListen) + extra() + Action.StartWake
    }

    companion object {
        /** 唤醒后等待用户说完一句话的最长时间。 */
        const val DEFAULT_LISTEN_TIMEOUT_MS = 8_000L
    }
}
