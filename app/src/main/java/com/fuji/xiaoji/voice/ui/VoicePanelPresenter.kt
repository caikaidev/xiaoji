package com.fuji.xiaoji.voice.ui

import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import com.fuji.xiaoji.R
import com.fuji.xiaoji.voice.HomeVoiceRuntime
import com.fuji.xiaoji.voice.VoiceController.PanelState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 本地 H5 模式恢复首页，由首页叠加原生语音浮层并保留通知；无 Bridge 的远程模式沿用以下浮层逻辑：
 *  - 小集在前台：浮层页面
 *  - 后台且未锁屏：有悬浮窗权限时直接在当前界面上加悬浮窗（不依赖后台启动页面），没有则尝试页面
 *  - 锁屏：浮层页面（showWhenLocked），并带全屏通知兜底
 * 不在前台时，同时在通知栏显示"正在听"和识别结果，即使浮层被系统拦下也能看到。
 */
internal class VoicePanelPresenter(
    context: Context,
    private val panel: StateFlow<PanelState?>,
    level: StateFlow<Float>,
    private val onCancel: () -> Unit,
) {
    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val windowManager = this.context.getSystemService(WindowManager::class.java)
    private val notifications = this.context.getSystemService(NotificationManager::class.java)

    private var overlay: View? = null
    private var overlayBinder: VoicePanelBinder? = null
    private var notifySession: Int? = null
    private var fullScreen = false

    init {
        scope.launch { panel.collect { render(it) } }
        scope.launch { level.collect { overlayBinder?.level = it } }
    }

    /** 新一轮唤醒，可在任意线程调用。 */
    fun show(session: Int) {
        scope.launch { showOnMain(session) }
    }

    private fun showOnMain(session: Int) {
        if (HomeVoiceRuntime.enabled) {
            // 首页复用原生动画浮层；不再另起 Activity/系统悬浮窗，避免重复展示。
            removeOverlay()
            notifySession = session
            fullScreen = false
            HomeVoiceRuntime.wake()
            render(panel.value)
            return
        }
        val foreground = isAppInForeground()
        val locked = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val useOverlay = !foreground && !locked && Settings.canDrawOverlays(context)
        Timber.i("Show voice panel: session=%d foreground=%s locked=%s overlay=%s", session, foreground, locked, useOverlay)
        if (!useOverlay || !showOverlay()) {
            removeOverlay()
            startPage()
        }
        if (!foreground) {
            notifySession = session
            fullScreen = locked && canUseFullScreenIntent()
            render(panel.value)
        }
    }

    private fun render(state: PanelState?) {
        if (state == null) {
            removeOverlay()
            cancelNotification()
            return
        }
        overlayBinder?.render(state)
        if (state.session == notifySession) {
            postNotification(state)
        } else if (notifySession != null) {
            cancelNotification()
        }
    }

    private fun showOverlay(): Boolean {
        if (overlay != null) return true
        return try {
            val themed = ContextThemeWrapper(context, R.style.Theme_Xiaoji_VoicePanel)
            val view = LayoutInflater.from(themed).inflate(R.layout.activity_voice_panel, null)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            )
            windowManager.addView(view, params)
            overlay = view
            overlayBinder = VoicePanelBinder(view) { onCancel() }.also { binder ->
                panel.value?.let { binder.render(it) }
            }
            true
        } catch (t: Throwable) {
            Timber.w(t, "Show voice overlay failed")
            false
        }
    }

    private fun removeOverlay() {
        val view = overlay ?: return
        overlay = null
        overlayBinder = null
        runCatching { windowManager.removeView(view) }.onFailure { Timber.w(it, "Remove voice overlay failed") }
    }

    private fun startPage() {
        // 后台启动页面需要"后台弹出页面"或悬浮窗权限，被系统拦下时只剩通知栏提示
        runCatching { context.startActivity(pageIntent()) }
            .onFailure { Timber.w(it, "Start voice panel page failed") }
    }

    private fun postNotification(state: PanelState) {
        ensureChannel()
        val content = PendingIntent.getActivity(
            context, 0, pageIntent(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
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
        if (fullScreen) builder.setFullScreenIntent(content, true)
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

    private fun canUseFullScreenIntent(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || notifications.canUseFullScreenIntent()

    private fun pageIntent(): Intent = if (HomeVoiceRuntime.enabled) HomeVoiceRuntime.homeIntent(context)
        else Intent(context, VoicePanelActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    private fun isAppInForeground(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private companion object {
        const val CHANNEL_ID = "voice_wake"
        const val NOTIFICATION_ID = 0x5617
        const val NOTIFICATION_TIMEOUT_MS = 60_000L
    }
}


