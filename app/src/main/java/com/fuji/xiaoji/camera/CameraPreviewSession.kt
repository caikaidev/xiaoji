package com.fuji.xiaoji.camera

/** 纯状态层：阻止重复建页、关闭中的重开，以及迟到的旧页面覆盖新请求。 */
class CameraPreviewSession {
    data class State(
        val phase: String = "closed", val mode: CameraMode = CameraMode.OVERVIEW,
        val visible: Boolean = false, val frameReady: Boolean = false, val error: String? = null,
        val hasBeenVisible: Boolean = false,
    ) {
        val backgrounded: Boolean get() = hasBeenVisible && !visible
        internal fun showsOverviewPicture(windowFocused: Boolean): Boolean =
            phase == "open" && mode == CameraMode.OVERVIEW && visible && windowFocused && frameReady && error == null

        fun isCurrentMode(requested: CameraMode): Boolean =
            mode == requested && error == null && (phase == "opening" || phase == "open")
    }
    var state = State()
        private set
    var token = 0L
        private set

    /** 返回 true 表示需要新建页面，false 表示仅切换已有/正在启动页面的模式。 */
    fun open(mode: CameraMode): Boolean {
        check(state.phase != "closing") { "摄像头页面正在关闭" }
        val launch = state.phase in setOf("closed", "error")
        if (launch) token++
        state = if (launch) State("opening", mode) else state.copy(mode = mode, frameReady = false, error = null)
        return launch
    }
    fun close() {
        if (state.phase !in setOf("closed", "error")) state = state.copy(phase = "closing")
    }
    fun attach(value: Long): Boolean {
        if (value != token || state.phase != "opening") return false
        state = state.copy(phase = "open")
        return true
    }
    fun update(value: Long, visible: Boolean = state.visible, frameReady: Boolean = state.frameReady, error: String? = state.error) {
        if (value == token && state.phase in setOf("open", "closing")) {
            state = state.copy(visible = visible, frameReady = frameReady, error = error,
                hasBeenVisible = state.hasBeenVisible || visible)
        }
    }
    fun select(value: Long, mode: CameraMode) {
        if (value == token && state.phase == "open") state = state.copy(mode = mode, frameReady = false, error = null)
    }
    fun detach(value: Long) {
        if (value == token) state = State(mode = state.mode)
    }
    fun launchTimeout(value: Long) {
        if (value == token && state.phase in setOf("opening", "closing")) {
            state = State("error", state.mode, error = "LAUNCH_TIMEOUT")
        }
    }
}
