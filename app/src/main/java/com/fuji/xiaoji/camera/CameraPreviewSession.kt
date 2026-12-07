package com.fuji.xiaoji.camera

/** 续期和超时只接手仍在启动或显示的同一个报警页。 */
internal fun CameraPreviewSession.currentBsdPage(page: Long?, finishing: Boolean): Long? =
    page?.takeIf { it == token && !finishing && (state.phase == "opening" || state.phase == "open") }

/** 当前报警可直接置前的页面必须已经 attach，过期或正在退出的页号交给关闭流程。 */
internal fun CameraPreviewSession.hasOpenBsdPage(page: Long?, ownerAvailable: Boolean): Boolean =
    ownerAvailable && page == token && state.phase == "open"

/** 纯状态层：阻止重复建页、关闭中的重开，以及迟到的旧页面覆盖新请求。 */
class CameraPreviewSession {
    data class State(
        val phase: String = "closed", val mode: CameraMode = CameraMode.OVERVIEW,
        val visible: Boolean = false, val frameReady: Boolean = false, val error: String? = null,
        val hasBeenVisible: Boolean = false,
        val wholeInput: Boolean = false,
    ) {
        val renderMode: CameraMode get() = if (wholeInput) CameraMode.OVERVIEW else mode
        val backgrounded: Boolean get() = hasBeenVisible && !visible
        internal fun showsOverviewPicture(windowFocused: Boolean): Boolean =
            phase == "open" && mode == CameraMode.OVERVIEW && visible && windowFocused && frameReady && error == null

        fun isCurrentMode(requested: CameraMode, wholeInput: Boolean = false): Boolean =
            mode == requested && this.wholeInput == wholeInput && error == null && (phase == "opening" || phase == "open")
    }
    var state = State()
        private set
    var token = 0L
        private set

    /** 保留正在启动或仍在前台的非告警预览，即使首帧尚未到达。 */
    internal fun keepPreviewDuringBsd(alarmPage: Long?, ownerAvailable: Boolean): Boolean =
        alarmPage != token && (state.phase == "opening" ||
            (state.phase == "open" && ownerAvailable && !state.backgrounded))

    /** 返回 true 表示需要新建页面，false 表示仅切换已有/正在启动页面的模式。 */
    fun open(mode: CameraMode, wholeInput: Boolean = false): Boolean {
        check(state.phase != "closing") { "摄像头页面正在关闭" }
        val launch = state.phase in setOf("closed", "error")
        if (launch) token++
        state = if (launch) State("opening", mode, wholeInput = wholeInput)
        else state.copy(mode = mode, wholeInput = wholeInput, frameReady = false, error = null)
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
    fun select(value: Long, mode: CameraMode, wholeInput: Boolean = false) {
        if (value == token && state.phase == "open") {
            state = state.copy(mode = mode, wholeInput = wholeInput, frameReady = false, error = null)
        }
    }
    fun detach(value: Long) {
        if (value == token) state = State(mode = state.mode, wholeInput = state.wholeInput)
    }
    fun launchTimeout(value: Long) {
        if (value == token && state.phase in setOf("opening", "closing")) {
            state = State("error", state.mode, error = "LAUNCH_TIMEOUT", wholeInput = state.wholeInput)
        }
    }
}
