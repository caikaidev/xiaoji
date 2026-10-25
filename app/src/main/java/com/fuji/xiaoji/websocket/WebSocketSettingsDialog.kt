package com.fuji.xiaoji.websocket

import android.content.Context
import android.text.InputType
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.fuji.foundation.websocket.WebSocketConfig

object WebSocketSettingsDialog {
    fun show(context: Context) {
        val config = ServerWebSocket.configuration(context)
        val enabled = CheckBox(context).apply { text = "启用服务器连接"; isChecked = config.enabled || config.url.isBlank() }
        val insecure = CheckBox(context).apply { text = "允许明文 ws（仅限受信任的局域网）"; isChecked = config.allowInsecure }
        val url = EditText(context).apply {
            hint = "wss://服务器地址/路径"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(config.url)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            addView(enabled)
            addView(url)
            addView(insecure)
            addView(TextView(context).apply {
                text = "地址留空时不连接。保存后对运行中的服务立即生效；服务停止时请先启动服务。有地址时语音走服务器；清空地址则走原有 Gemini 流程。"
            })
        }
        val dialog = AlertDialog.Builder(context).setTitle("WebSocket 设置").setView(content)
            .setNegativeButton("取消", null).setPositiveButton("保存", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val cleanedUrl = WebSocketConfig.cleanUrlInput(url.text.toString())
                if (cleanedUrl != url.text.toString()) url.setText(cleanedUrl)
                val updated = WebSocketConfig(cleanedUrl, enabled.isChecked, insecure.isChecked)
                val error = updated.validationError()
                if (error != null) url.error = error else {
                    ServerWebSocket.save(context, updated)
                    dialog.dismiss()
                }
            }
        }
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }
}
