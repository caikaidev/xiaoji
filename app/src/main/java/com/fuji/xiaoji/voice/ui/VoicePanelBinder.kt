package com.fuji.xiaoji.voice.ui

import android.content.Context
import android.view.View
import android.widget.TextView
import com.fuji.xiaoji.R
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.voice.VoiceController.PanelState

/**
 * 浮层布局 `activity_voice_panel` 的展示逻辑，页面（[VoicePanelActivity]）和悬浮窗（[VoicePanelPresenter]）共用。
 * 点透明空白处调用 [onClose]，点卡片本身不关闭。
 */
internal class VoicePanelBinder(root: View, onClose: () -> Unit) {

    private val context = root.context
    private val wave: VoiceWaveView = root.findViewById(R.id.voice_wave)
    private val title: TextView = root.findViewById(R.id.voice_panel_title)
    private val content: TextView = root.findViewById(R.id.voice_panel_text)

    init {
        root.findViewById<View>(R.id.voice_panel_root).setOnClickListener { onClose() }
        root.findViewById<View>(R.id.voice_panel_card).setOnClickListener { }
    }

    var level: Float
        get() = wave.level
        set(value) {
            wave.level = value
        }

    fun render(panel: PanelState) {
        wave.active = panel.phase == PanelState.Phase.LISTENING
        title.text = titleOf(context, panel)
        content.text = textOf(context, panel)
    }

    companion object {
        fun titleOf(context: Context, panel: PanelState): String = when (panel.phase) {
            PanelState.Phase.REPLYING -> panel.text.ifBlank { context.getString(R.string.voice_panel_listening) }
            PanelState.Phase.LISTENING -> context.getString(R.string.voice_panel_listening)
            PanelState.Phase.DONE -> context.getString(
                when {
                    panel.error != null -> R.string.voice_panel_failed
                    panel.text.isEmpty() -> R.string.voice_panel_no_speech
                    panel.pending -> R.string.voice_panel_thinking
                    else -> R.string.voice_panel_heard
                },
            ).let { default -> panel.answer ?: default }
        }

        fun textOf(context: Context, panel: PanelState): String = when (panel.phase) {
            PanelState.Phase.REPLYING -> context.getString(R.string.voice_panel_hint)
            PanelState.Phase.LISTENING -> panel.text.ifEmpty { context.getString(R.string.voice_panel_hint) }
            PanelState.Phase.DONE -> when {
                panel.error != null -> panel.error
                panel.text.isEmpty() -> context.getString(R.string.voice_panel_retry_hint, VoiceController.keywordLabel)
                else -> panel.text
            }
        }
    }
}

