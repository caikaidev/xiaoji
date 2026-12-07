package com.fuji.xiaoji.voice.ui

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.PowerManager
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import com.fuji.xiaoji.websocket.ExternalAppLauncher
import com.fuji.xiaoji.R
import com.fuji.xiaoji.voice.HomeVoiceRuntime
import com.fuji.xiaoji.voice.VoiceController.PanelState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/** 本地首页显示内嵌语音反馈，远程模式在其他应用上方显示半透明语音卡片。 */
internal class VoicePanelPresenter(
    context: Context,
    private val panel: StateFlow<PanelState?>,
    level: StateFlow<Float>,
    private val onCancel: () -> Unit,
) {
    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications = this.context.getSystemService(NotificationManager::class.java)

    private val windows = this.context.getSystemService(WindowManager::class.java)
    private var overlay: View? = null
    private var binder: VoicePanelBinder? = null
    private var overlaySession: Int? = null
    private var hiddenForAppLaunch: Int? = null
    private var notifySession: Int? = null

    init {
        scope.launch { level.collect { binder?.level = it } }
        scope.launch { panel.collect { render(it) } }
    }

    /** 新一轮唤醒，可在任意线程调用。 */
    fun show(session: Int) {
        scope.launch { showOnMain(session) }
    }

    private fun showOnMain(session: Int) {
        val state = panel.value?.takeIf { it.session == session } ?: return
        if (hiddenForAppLaunch == session) return
        hiddenForAppLaunch = null
        removeOverlay()
        if (HomeVoiceRuntime.enabled) {
            // 首页复用原生动画浮层；不再另起 Activity/系统悬浮窗，避免重复展示。
            notifySession = session
            HomeVoiceRuntime.wake()
            render(panel.value)
            return
        }
        val host = ExternalAppLauncher.focusedActivity()
        if (context.getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            !context.getSystemService(PowerManager::class.java).isInteractive
        ) {
            Timber.i("VoicePanel session=%d presentation=screen_inactive", session)
            return
        }
        if (host == null) {
            showOverlay(state)
            return
        }
        Timber.i("VoicePanel session=%d presentation=foreground host=%s", session, host.localClassName)
        if (host !is VoicePanelActivity) {
            runCatching { host.startActivity(Intent(host, VoicePanelActivity::class.java)) }
                .onFailure { Timber.w(it, "VoicePanel session=%d open_failed", session) }
        }
    }

    private fun showOverlay(state: PanelState) {
        if (!Settings.canDrawOverlays(context)) {
            Timber.w("VoicePanel session=%d overlay_permission_missing", state.session)
            return
        }
        runCatching {
            val themed = ContextThemeWrapper(context, R.style.Theme_Xiaoji_VoicePanel)
            val view = LayoutInflater.from(themed).inflate(R.layout.activity_voice_panel, null)
            val panelBinder = VoicePanelBinder(view, onCancel)
            val metrics = themed.resources.displayMetrics
            // 窗口只占卡片区域，预览的其余部分仍可操作。
            val width = minOf(metrics.widthPixels, (512 * metrics.density).toInt())
            val params = WindowManager.LayoutParams(width, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
            params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            panelBinder.render(state)
            windows.addView(view, params)
            overlay = view
            binder = panelBinder
            overlaySession = state.session
            Timber.i("VoicePanel session=%d overlay_shown", state.session)
        }.onFailure { Timber.w(it, "VoicePanel session=%d overlay_failed", state.session) }
    }

    /** 主线程同步撤掉系统浮窗，再提交页面启动；语音会话继续处理回执。 */
    fun launchExternalApp(packageName: String, launch: () -> Unit) {
        val session = panel.value?.session
        if (session == null || HomeVoiceRuntime.enabled) {
            launch()
            return
        }
        val wasVisible = overlaySession == session
        hiddenForAppLaunch = session
        if (wasVisible) {
            Timber.i("VoicePanel session=%d dismiss_before_app_launch package=%s", session, packageName)
            removeOverlay()
        }
        try {
            launch()
        } catch (error: RuntimeException) {
            hiddenForAppLaunch = null
            if (wasVisible && panel.value?.session == session) showOnMain(session)
            throw error
        }
    }

    private fun removeOverlay() {
        val view = overlay ?: return
        runCatching { windows.removeViewImmediate(view) }
            .onSuccess { Timber.i("VoicePanel session=%s overlay_dismissed", overlaySession) }
            .onFailure { Timber.w(it, "VoicePanel session=%s overlay_remove_failed", overlaySession) }
        overlay = null
        binder = null
        overlaySession = null
    }

    private fun render(state: PanelState?) {
        if (state != null && state.session == overlaySession) binder?.render(state) else removeOverlay()
        if (state == null) {
            cancelNotification()
            return
        }
        if (state.session == notifySession) {
            postNotification(state)
        } else if (notifySession != null) {
            cancelNotification()
        }
    }

    private fun postNotification(state: PanelState) {
        ensureChannel()
        val content = PendingIntent.getActivity(
            context, 0, HomeVoiceRuntime.homeIntent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = if (state.phase == PanelState.Phase.DONE) {
            VoicePanelBinder.titleOf(context, state)
        } else {
            context.getString(R.string.voice_notify_listening)
        }
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(VoicePanelBinder.textOf(context, state))
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(content)
            .setOnlyAlertOnce(true)
            .setOngoing(state.phase != PanelState.Phase.DONE)
            .setAutoCancel(true)
            .setTimeoutAfter(NOTIFICATION_TIMEOUT_MS)
        runCatching { notifications.notify(NOTIFICATION_ID, builder.build()) }
            .onFailure { Timber.w(it, "Post voice notification failed") }
    }

    private fun cancelNotification() {
        if (notifySession == null) return
        notifySession = null
        notifications.cancel(NOTIFICATION_ID)
    }

    private fun ensureChannel() {
        if (notifications.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.voice_notify_channel),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.voice_notify_channel_desc)
            // 不响铃不振动：提示音会被正在进行的听写录进去
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notifications.createNotificationChannel(channel)
    }

    private companion object {
        const val CHANNEL_ID = "voice_wake"
        const val NOTIFICATION_ID = 0x5617
        const val NOTIFICATION_TIMEOUT_MS = 60_000L
    }
}


