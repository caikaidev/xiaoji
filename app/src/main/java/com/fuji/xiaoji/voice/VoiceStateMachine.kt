package com.fuji.xiaoji.voice

/**
 * 语音交互状态机（纯逻辑）：
 * 等待唤醒 → 唤醒（弹浮层、回应"在呢"）→ 听用户说话并转文字 → 交出结果 → 回到等待唤醒。
 *
 * 只描述"收到什么事件后该做什么"，不碰 SDK、网络和线程；由 [VoiceController] 执行返回的动作。
 * 每轮对话带递增的 session，迟到的回调（属于已结束的一轮）会被忽略。
 */
class VoiceStateMachine {

    sealed class State {
        /** SDK 未就绪（未授权、资源未准备、缺权限等）。 */
        object Stopped : State()
        object WaitingWake : State()
        /** 正在播报回应（"在呢"）。 */
        data class Replying(val session: Int) : State()
        /** 正在听写。 */
        data class Listening(val session: Int) : State()
        /** 听写已结束，等待回复或下一句；整轮会话仍占用唤醒入口。 */
        data class Holding(val session: Int) : State()
    }

    sealed class Event {
        /** SDK 就绪（或从错误中恢复），开始等待唤醒。 */
        object Ready : Event()
        object Wake : Event()
        /** 手动模式在一句处理完毕后继续听写。 */
        data class ResumeListen(val session: Int) : Event()
        data class ReplyDone(val session: Int) : Event()
        data class Partial(val session: Int, val text: String) : Event()
        /** 听写结束；[text] 为空表示没听到内容。 */
        data class Final(val session: Int, val text: String) : Event()
        /** 听写到时：停止送音频，等服务端返回最终结果。 */
        data class ListenTimeout(val session: Int) : Event()
        /** 听写失败（网络、鉴权、服务未开通等），只结束本轮，不影响唤醒。 */
        data class ListenError(val session: Int, val message: String) : Event()
        /** 用户手动关闭浮层。 */
        object Cancel : Event()
        /** 唤醒引擎或麦克风出错。 */
        data class Error(val message: String) : Event()
        object Stop : Event()
    }

    sealed class Action {
        object StartWake : Action()
        object StopWake : Action()
        /** 弹出浮层并开始动画。 */
        data class ShowPanel(val session: Int) : Action()
        data class PlayReply(val session: Int) : Action()
        /** 开始听写，[timeoutMs] 后投递 [Event.ListenTimeout]。 */
        data class StartListen(val session: Int, val timeoutMs: Long) : Action()
        data class ShowPartial(val text: String) : Action()
        /** 不再送音频，等服务端返回最终结果。 */
        object EndListenInput : Action()
        /** 停止播报与听写。 */
        object StopListen : Action()
        /** 本轮结束：[text] 为识别结果（为空表示没听清），[error] 为失败原因。 */
        data class Finish(val text: String?, val error: String?) : Action()
        object ClosePanel : Action()
        data class ReportError(val message: String) : Action()
    }

    var state: State = State.Stopped
        private set

    private var nextSession = 1

    fun handle(event: Event, listenTimeoutMs: Long = DEFAULT_LISTEN_TIMEOUT_MS): List<Action> {
        val current = state
        return when (event) {
            Event.Ready -> if (current == State.Stopped) {
                state = State.WaitingWake
                listOf(Action.StartWake)
            } else {
                emptyList()
            }

            Event.Wake -> if (current == State.WaitingWake) {
                val session = nextSession++
                state = State.Replying(session)
                listOf(Action.StopWake, Action.ShowPanel(session), Action.PlayReply(session))
            } else {
                emptyList()
            }

            is Event.ReplyDone -> if (current == State.Replying(event.session)) {
                state = State.Listening(event.session)
                listOf(Action.StartListen(event.session, listenTimeoutMs))
            } else {
                emptyList()
            }

            is Event.ResumeListen -> if (current == State.Holding(event.session)) {
                state = State.Listening(event.session)
                listOf(Action.StartListen(event.session, listenTimeoutMs))
            } else {
                emptyList()
            }

            is Event.Partial -> if (current == State.Listening(event.session)) {
                listOf(Action.ShowPartial(event.text))
            } else {
                emptyList()
            }

            is Event.ListenTimeout -> if (current == State.Listening(event.session)) {
                listOf(Action.EndListenInput)
            } else {
                emptyList()
            }

            is Event.Final -> finish(current, event.session, event.text.trim().ifEmpty { null }, null)
            is Event.ListenError -> finish(current, event.session, null, event.message)

            Event.Cancel -> when (current) {
                is State.Replying, is State.Listening, is State.Holding -> {
                    state = State.WaitingWake
                    listOf(Action.StopListen, Action.ClosePanel, Action.StartWake)
                }
                else -> emptyList()
            }

            is Event.Error -> {
                state = State.Stopped
                stopActions(current) + Action.ReportError(event.message)
            }

            Event.Stop -> {
                state = State.Stopped
                stopActions(current)
            }
        }
    }

    private fun finish(current: State, session: Int, text: String?, error: String?): List<Action> {
        val inRound = current == State.Replying(session) || current == State.Listening(session)
        if (!inRound) return emptyList()
        state = State.Holding(session)
        return listOf(Action.StopListen, Action.Finish(text, error))
    }

    private fun stopActions(current: State): List<Action> = when (current) {
        State.WaitingWake -> listOf(Action.StopWake)
        is State.Replying, is State.Listening, is State.Holding -> listOf(Action.StopListen, Action.ClosePanel)
        State.Stopped -> emptyList()
    }

    companion object {
        /** 唤醒后最多听多久（讯飞会在说完后自动断句，这是兜底）。 */
        const val DEFAULT_LISTEN_TIMEOUT_MS = 12_000L
    }
}

