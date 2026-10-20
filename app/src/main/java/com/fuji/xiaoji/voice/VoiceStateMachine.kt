package com.fuji.xiaoji.voice

/**
 * 语音唤醒状态机（纯逻辑）：等待唤醒 → 唤醒 → 反馈后重新等待唤醒。
 *
 * 只描述"收到什么事件后该做什么"，不碰 SDK 和线程；由 [VoiceController] 执行返回的动作。
 * 唤醒后结束并重开唤醒会话，避免同一句话连续触发多次。
 */
class VoiceStateMachine {

    sealed class State {
        /** SDK 未就绪（未授权、资源未准备、缺权限等）。 */
        object Stopped : State()
        object WaitingWake : State()
    }

    sealed class Event {
        /** SDK 就绪（或从错误中恢复），开始等待唤醒。 */
        object Ready : Event()
        object Wake : Event()
        data class Error(val message: String) : Event()
        object Stop : Event()
    }

    sealed class Action {
        object StartWake : Action()
        object StopWake : Action()
        /** 唤醒反馈：把 App 拉到前台并提示音。 */
        object WakeFeedback : Action()
        data class ReportError(val message: String) : Action()
    }

    var state: State = State.Stopped
        private set

    fun handle(event: Event): List<Action> {
        val current = state
        return when (event) {
            Event.Ready -> if (current == State.Stopped) {
                state = State.WaitingWake
                listOf(Action.StartWake)
            } else {
                emptyList()
            }

            Event.Wake -> if (current == State.WaitingWake) {
                listOf(Action.StopWake, Action.WakeFeedback, Action.StartWake)
            } else {
                emptyList()
            }

            is Event.Error -> {
                state = State.Stopped
                val stop = if (current == State.WaitingWake) listOf(Action.StopWake) else emptyList()
                stop + Action.ReportError(event.message)
            }

            Event.Stop -> {
                state = State.Stopped
                if (current == State.WaitingWake) listOf(Action.StopWake) else emptyList()
            }
        }
    }
}
