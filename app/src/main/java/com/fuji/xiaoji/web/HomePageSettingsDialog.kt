package com.fuji.xiaoji.web

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.fuji.xiaoji.R

object HomePageSettingsDialog {
    fun show(context: Context, onSaved: () -> Unit) {
        val url = EditText(context).apply {
            hint = "https://example.com/"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(HomePageSettings.url(context))
            setSelection(text.length)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            addView(url)
            addView(TextView(context).apply { setText(R.string.home_url_help) })
        }
        fun save(value: String) {
            HomePageSettings.save(context, value)
            onSaved()
            Toast.makeText(context, R.string.home_url_saved, Toast.LENGTH_SHORT).show()
        }
        val dialog = AlertDialog.Builder(context).setTitle(R.string.home_url_title).setView(content)
            .setNegativeButton("取消", null)
            .setNeutralButton(R.string.home_url_reset) { _, _ -> save("") }
            .setPositiveButton("保存", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = url.text.toString().trim()
                val error = HomePagePolicy.configurationError(value)
                if (error != null) {
                    url.error = error
                } else {
                    save(value)
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }
}
