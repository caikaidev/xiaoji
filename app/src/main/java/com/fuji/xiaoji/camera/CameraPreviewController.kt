package com.fuji.xiaoji.camera

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference

/** H5/原生入口共用的设备执行器；未来 WS 适配器也调用这里，不另起一套摄像头生命周期。 */
object CameraPreviewController {
    const val EXTRA_TOKEN = "camera.commandToken"
    private val session = CameraPreviewSession()
    private val main = Handler(Looper.getMainLooper())
    private var activity = WeakReference<HikCameraActivity>(null)
    private val mutableState = MutableStateFlow(session.state)
    val state = mutableState.asStateFlow()

    var commandSource = "本机预览"
        private set

    var fullscreen = false
        private set

    fun open(context: Context, mode: CameraMode, source: String = "本机预览", fullscreen: Boolean = false) {
        checkMain()
        val launch = session.open(mode)
        commandSource = source
        this.fullscreen = fullscreen
        publish()
        if (!launch) {
            val owner = activity.get() ?: return
            owner.applyRequestedMode(mode)
            if (!session.state.visible) {
                context.startActivity(Intent(context, HikCameraActivity::class.java)
                    .putExtra(EXTRA_TOKEN, session.token)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            }
            return
        }
        val token = session.token
        try {
            context.startActivity(Intent(context, HikCameraActivity::class.java)
                .putExtra(EXTRA_TOKEN, token).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            main.postDelayed({
                if (activity.get() == null) { session.launchTimeout(token); publish() }
            }, 5_000)
        } catch (e: Exception) {
            session.launchTimeout(token)
            publish()
            throw e
        }
    }

    fun close() {
        checkMain()
        session.close()
        publish()
        activity.get()?.finish()
    }

    fun attach(owner: HikCameraActivity, token: Long): CameraMode? {
        checkMain()
        if (!session.attach(token)) return null
        activity = WeakReference(owner)
        publish()
        return session.state.mode
    }

    fun update(owner: HikCameraActivity, visible: Boolean? = null, frameReady: Boolean? = null, error: String? = null) {
        if (activity.get() !== owner) return
        session.update(session.token, visible ?: session.state.visible, frameReady ?: session.state.frameReady, error ?: session.state.error)
        publish()
    }

    fun previewStatus(owner: HikCameraActivity, ready: Boolean, error: String?) {
        if (activity.get() !== owner) return
        session.update(session.token, frameReady = ready, error = error)
        publish()
    }

    fun selected(owner: HikCameraActivity, mode: CameraMode) {
        if (activity.get() === owner) { session.select(session.token, mode); publish() }
    }

    fun detach(owner: HikCameraActivity, token: Long) {
        if (activity.get() != null && activity.get() !== owner) return
        if (activity.get() === owner) activity.clear()
        session.detach(token)
        publish()
    }

    private fun publish() { mutableState.value = session.state }
    private fun checkMain() { check(Looper.myLooper() == Looper.getMainLooper()) }
}
