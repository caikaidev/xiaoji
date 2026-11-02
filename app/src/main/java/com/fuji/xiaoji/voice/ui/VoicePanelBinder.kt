package com.fuji.xiaoji.voice.ui

import android.animation.ValueAnimator
import android.content.Context
import android.view.View
import android.widget.TextView
import android.widget.ScrollView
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

    private val rootClose: View = root.findViewById(R.id.voice_panel_close)
    private val scroll: ScrollView = root.findViewById(R.id.voice_panel_scroll)
    private var renderedSession: Int? = null
    private var renderedPhase: PanelState.Phase? = null
    private var renderedAnswer: String? = null

    init {
        root.findViewById<View>(R.id.voice_panel_root).setOnClickListener { onClose() }
        root.findViewById<View>(R.id.voice_panel_close).setOnClickListener { onClose() }
        root.findViewById<View>(R.id.voice_panel_card).apply {
            setOnClickListener { }
            if (ValueAnimator.areAnimatorsEnabled()) {
                alpha = 0f
                translationY = 16f * resources.displayMetrics.density
                animate().alpha(1f).translationY(0f).setDuration(220L).start()
            }
        }
    }

    var level: Float
        get() = wave.level
        set(value) {
            wave.level = value
        }

    fun render(panel: PanelState) {
        wave.active = panel.phase == PanelState.Phase.LISTENING || panel.pending
        title.text = context.getString(when {
            panel.phase == PanelState.Phase.REPLYING -> R.string.voice_panel_replying
            panel.phase == PanelState.Phase.LISTENING -> R.string.voice_panel_listening
            panel.error != null -> R.string.voice_panel_failed
            panel.pending -> R.string.voice_panel_thinking
            panel.answer != null -> R.string.voice_panel_answered
            panel.text.isEmpty() -> R.string.voice_panel_no_speech
            else -> R.string.voice_panel_heard
        })
        if (panel.manual) title.append(" · 手动模式")
        rootClose.contentDescription = if (panel.manual) "停止手动会话" else "关闭语音会话"
        // 回复放在可滚动的正文中，避免长回复挤占状态标题或溢出屏幕。
        content.text = if (panel.error == null && panel.answer != null) {
            listOfNotNull(
                panel.text.takeIf { it.isNotBlank() }?.let {
                    context.getString(R.string.voice_panel_query_label, it)
                },
                panel.answer,
            ).joinToString("\n\n")
        } else textOf(context, panel)
        if (renderedSession != panel.session || renderedPhase != panel.phase || renderedAnswer != panel.answer) {
            scroll.scrollTo(0, 0)
        }
        renderedSession = panel.session
        renderedPhase = panel.phase
        renderedAnswer = panel.answer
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
            PanelState.Phase.LISTENING -> panel.text.ifEmpty { if (panel.manual) "请说话，点击关闭按钮停止" else context.getString(R.string.voice_panel_hint) }
            PanelState.Phase.DONE -> when {
                panel.error != null -> panel.error
                panel.text.isEmpty() -> if (panel.manual) "手动会话仍在进行，即将继续听；点击关闭按钮停止" else context.getString(R.string.voice_panel_retry_hint, VoiceController.keywordLabel)
                else -> panel.text
            }
        }
    }
}


