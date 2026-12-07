package com.fuji.xiaoji.voice.ui

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.PowerManager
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

/** 本地首页显示内嵌语音反馈，远程首页仅在小集窗口拥有焦点时显示语音页面。 */
internal class VoicePanelPresenter(
    context: Context,
    private val panel: StateFlow<PanelState?>,
) {
    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications = this.context.getSystemService(NotificationManager::class.java)

    private var notifySession: Int? = null

    init {
        scope.launch { panel.collect { render(it) } }
    }

    /** 新一轮唤醒，可在任意线程调用。 */
    fun show(session: Int) {
        scope.launch { showOnMain(session) }
    }

    private fun showOnMain(session: Int) {
        if (HomeVoiceRuntime.enabled) {
            // 首页复用原生动画浮层；不再另起 Activity/系统悬浮窗，避免重复展示。
            notifySession = session
            HomeVoiceRuntime.wake()
            render(panel.value)
            return
        }
        val host = ExternalAppLauncher.focusedActivity()
        if (host == null || context.getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            !context.getSystemService(PowerManager::class.java).isInteractive
        ) {
            Timber.i("VoicePanel session=%d presentation=background", session)
            return
        }
        Timber.i("VoicePanel session=%d presentation=foreground host=%s", session, host.localClassName)
        if (host !is VoicePanelActivity) {
            runCatching { host.startActivity(Intent(host, VoicePanelActivity::class.java)) }
                .onFailure { Timber.w(it, "VoicePanel session=%d open_failed", session) }
        }
    }

    private fun render(state: PanelState?) {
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


