package com.fuji.xiaoji.voice.ui

import android.os.Build
import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import com.fuji.xiaoji.permission.PermissionGuardActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fuji.xiaoji.R
import com.fuji.xiaoji.voice.VoiceController
import kotlinx.coroutines.launch

/**
 * 唤醒后的语音浮层页面：小集在前台、或锁屏时使用（后台未锁屏时优先用悬浮窗，见 [VoicePanelPresenter]）。
 * 浮层的开关由 [VoiceController.panel] 驱动；点空白处或返回键关闭本轮。
 */
class VoicePanelActivity : PermissionGuardActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (permissionGateBlocked) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        setContentView(R.layout.activity_voice_panel)
        val binder = VoicePanelBinder(findViewById(R.id.voice_panel_root)) { close() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = close()
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VoiceController.panel.collect { panel ->
                        if (panel == null) finish() else binder.render(panel)
                    }
                }
                launch { VoiceController.level.collect { binder.level = it } }
            }
        }
    }

    private fun close() {
        VoiceController.cancelPanel()
        finish()
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(0, android.R.anim.fade_out)
    }
}

