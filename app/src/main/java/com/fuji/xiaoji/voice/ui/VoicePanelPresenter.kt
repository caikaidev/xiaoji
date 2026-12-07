package com.fuji.xiaoji.voice.ui

import android.app.KeyguardManager
import android.content.Intent
import android.os.PowerManager
import androidx.annotation.MainThread
import com.fuji.xiaoji.MainActivity
import com.fuji.xiaoji.voice.HomeVoiceRuntime
import com.fuji.xiaoji.websocket.ExternalAppLauncher
import timber.log.Timber

/** 唤醒只在当前拥有焦点的小集页面展示反馈，听写和指令执行由服务负责。 */
internal object VoicePanelPresenter {
    @MainThread
    fun show(session: Int) {
        val host = ExternalAppLauncher.focusedActivity()
        if (host == null || host.getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            !host.getSystemService(PowerManager::class.java).isInteractive
        ) {
            Timber.i("VoicePanel session=%d presentation=background", session)
            return
        }
        if ((host is MainActivity && HomeVoiceRuntime.enabled) || host is VoicePanelActivity) {
            Timber.i("VoicePanel session=%d presentation=embedded host=%s", session, host.localClassName)
            return
        }
        Timber.i("VoicePanel session=%d presentation=panel host=%s", session, host.localClassName)
        runCatching { host.startActivity(Intent(host, VoicePanelActivity::class.java)) }
            .onFailure { Timber.w(it, "VoicePanel session=%d open_failed", session) }
    }
}
