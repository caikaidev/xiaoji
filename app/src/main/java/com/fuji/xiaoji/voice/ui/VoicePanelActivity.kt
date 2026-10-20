package com.fuji.xiaoji.voice.ui

import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fuji.xiaoji.R
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.voice.VoiceController.PanelState
import kotlinx.coroutines.launch

/**
 * 唤醒后的语音浮层：半透明盖在当前界面（任意 App 或锁屏）上，显示动画、回应和实时识别文字。
 * 浮层的开关由 [VoiceController.panel] 驱动；点空白处或返回键关闭本轮。
 */
class VoicePanelActivity : AppCompatActivity() {

    private lateinit var wave: VoiceWaveView
    private lateinit var title: TextView
    private lateinit var content: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        setContentView(R.layout.activity_voice_panel)
        wave = findViewById(R.id.voice_wave)
        title = findViewById(R.id.voice_panel_title)
        content = findViewById(R.id.voice_panel_text)

        findViewById<View>(R.id.voice_panel_root).setOnClickListener { close() }
        // 点卡片本身不关闭
        findViewById<View>(R.id.voice_panel_card).setOnClickListener { }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = close()
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { VoiceController.panel.collect { render(it) } }
                launch { VoiceController.level.collect { wave.level = it } }
            }
        }
    }

    private fun render(panel: PanelState?) {
        if (panel == null) {
            finish()
            return
        }
        when (panel.phase) {
            PanelState.Phase.REPLYING -> {
                wave.active = false
                title.text = panel.text.ifBlank { getString(R.string.voice_panel_listening) }
                content.setText(R.string.voice_panel_hint)
            }
            PanelState.Phase.LISTENING -> {
                wave.active = true
                title.setText(R.string.voice_panel_listening)
                content.text = panel.text.ifEmpty { getString(R.string.voice_panel_hint) }
            }
            PanelState.Phase.DONE -> {
                wave.active = false
                when {
                    panel.error != null -> {
                        title.setText(R.string.voice_panel_failed)
                        content.text = panel.error
                    }
                    panel.text.isEmpty() -> {
                        title.setText(R.string.voice_panel_no_speech)
                        content.setText(R.string.voice_panel_retry_hint)
                    }
                    else -> {
                        title.setText(R.string.voice_panel_heard)
                        content.text = panel.text
                    }
                }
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
