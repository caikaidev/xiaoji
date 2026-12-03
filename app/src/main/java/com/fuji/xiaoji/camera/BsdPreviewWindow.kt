package com.fuji.xiaoji.camera

internal const val FRAME_FRESH_MS = 5_000L

/** 一次主线程采样，显示屏编号来自已附着的窗口。 */
internal data class BsdWindow(val displayId: Int?, val taskId: Int, val focused: Boolean)

internal enum class BsdPreviewAction { WAIT_WINDOW, BRING_TO_FRONT, WAIT_FRAME, SHOWING }

internal fun bsdPreviewAction(
    home: BsdWindow?, preview: BsdWindow?, state: CameraPreviewSession.State,
    ownsFullscreenPage: Boolean, frameAgeMs: Long?, stopped: Boolean,
): BsdPreviewAction {
    if (!ownsFullscreenPage || state.phase != "open" || state.mode != CameraMode.OVERVIEW || preview == null)
        return BsdPreviewAction.WAIT_WINDOW
    // 已经离开前台的旧页面仍可恢复；临时弹窗取走焦点不会触发这个条件。
    if (stopped && state.backgrounded) return BsdPreviewAction.BRING_TO_FRONT
    if (preview.displayId == null) return BsdPreviewAction.WAIT_WINDOW
    if (home?.focused == true && home.displayId == preview.displayId) return BsdPreviewAction.BRING_TO_FRONT
    if (!state.visible || !preview.focused) return BsdPreviewAction.WAIT_WINDOW
    val pictureReady = state.showsOverviewPicture(preview.focused) && frameAgeMs != null && frameAgeMs < FRAME_FRESH_MS
    return if (pictureReady) BsdPreviewAction.SHOWING else BsdPreviewAction.WAIT_FRAME
}
