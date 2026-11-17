package com.fuji.xiaoji.voice

import android.content.Context
import android.text.InputType
import android.widget.EditText
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** 手动会话超时始终启用；修改后从下一轮手动唤醒生效。 */
object ManualVoiceSettings {
    private const val DEFAULT_MINUTES = 5
    private const val KEY = "manual_timeout_minutes"

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences("voice_session", Context.MODE_PRIVATE)

    fun timeoutMs(context: Context): Long =
        preferences(context).getInt(KEY, DEFAULT_MINUTES).coerceIn(1, 30) * 60_000L

    fun showDialog(context: Context, onSaved: () -> Unit = {}) {
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
            hint = "1–30 分钟，默认 5 分钟"
            setText((timeoutMs(context) / 60_000L).toString())
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("手动唤醒超时")
            .setMessage("手动唤醒后持续保持会话，点击浮层关闭按钮停止。超时自动结束，防止卡死。修改从下一轮生效。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val minutes = input.text.toString().toIntOrNull()
                if (minutes == null || minutes !in 1..30) {
                    input.error = "请输入 1–30 分钟"
                } else {
                    preferences(context).edit().putInt(KEY, minutes).apply()
                    onSaved()
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }
}

