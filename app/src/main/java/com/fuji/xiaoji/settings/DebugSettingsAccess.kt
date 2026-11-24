package com.fuji.xiaoji.settings

import android.app.Activity
import android.content.Intent
import android.text.InputType
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import java.security.MessageDigest
import java.util.UUID

/** 授权仅在当前进程和任务栈内有效；退出调试设置时锁定。 */
internal object DebugSettingsAccess {
    private const val EXTRA_SESSION = "debug_settings_session"
    private data class Session(val taskId: Int, val token: String)
    private var session: Session? = null

    fun ownsSession(activity: Activity): Boolean =
        session?.let { it.taskId == activity.taskId && it.token == activity.intent.getStringExtra(EXTRA_SESSION) } == true

    fun lock(activity: Activity) {
        if (ownsSession(activity)) session = null
    }

    fun allowPage(activity: Activity): Boolean {
        if (!BuildConfig.PRODUCTION || session?.taskId == activity.taskId) return true
        activity.finish()
        return false
    }

    fun prompt(activity: Activity): AlertDialog {
        val input = TextInputEditText(activity).apply {
            setHint(R.string.settings_debug_password_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_DONE
            isSaveEnabled = false
        }
        val content = FrameLayout(activity).apply {
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            addView(input, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.settings_debug_unlock_title)
            .setView(content)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.settings_debug_unlock, null)
            .create()

        fun submit() {
            val password = input.text?.toString().orEmpty()
            val digest = MessageDigest.getInstance("SHA-256").digest(password.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (!MessageDigest.isEqual(digest.toByteArray(), BuildConfig.DEBUG_SETTINGS_PASSWORD_HASH.toByteArray())) {
                input.error = activity.getString(R.string.settings_debug_password_error)
                return
            }
            val grant = Session(activity.taskId, UUID.randomUUID().toString())
            session = grant
            input.text?.clear()
            dialog.dismiss()
            activity.startActivity(Intent(activity, DebugSettingsActivity::class.java).putExtra(EXTRA_SESSION, grant.token))
        }

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submit() }
            input.setOnEditorActionListener { _, action, _ ->
                if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
                submit()
                true
            }
            input.requestFocus()
        }
        dialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        dialog.show()
        return dialog
    }
}
