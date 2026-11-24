package com.fuji.xiaoji.settings

import android.os.Bundle
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import com.fuji.xiaoji.AppHostActivity
import com.fuji.xiaoji.R
import com.fuji.xiaoji.web.HomePagePolicy
import com.fuji.xiaoji.web.HomePageSettings
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/** 首页地址独立编辑，保存后由首页恢复前台时加载。 */
class HomeSettingsActivity : AppHostActivity() {
    private lateinit var url: TextInputEditText
    private lateinit var urlLayout: TextInputLayout

    override fun onResume() {
        super.onResume()
        DebugSettingsAccess.allowPage(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!DebugSettingsAccess.allowPage(this)) return
        if (permissionGateBlocked) return
        showSettingsPage(R.string.settings_home_title, R.layout.settings_home)
        url = findViewById(R.id.settings_home_url)
        urlLayout = findViewById(R.id.settings_home_url_layout)
        // 重建时让系统恢复尚未保存的输入，不用已保存配置覆盖它。
        if (savedInstanceState == null) url.setText(HomePageSettings.url(this))

        findViewById<MaterialButton>(R.id.settings_home_save).setOnClickListener {
            val value = url.text?.toString().orEmpty().trim()
            val error = HomePagePolicy.configurationError(value)
            urlLayout.error = error
            if (error == null) save(value) else url.requestFocus()
        }
        findViewById<MaterialButton>(R.id.settings_home_reset).setOnClickListener { save("") }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (url.text?.toString().orEmpty().trim() == HomePageSettings.url(this@HomeSettingsActivity)) {
                    finish()
                } else {
                    MaterialAlertDialogBuilder(this@HomeSettingsActivity)
                        .setTitle(R.string.settings_home_unsaved_title)
                        .setMessage(R.string.settings_home_unsaved_message)
                        .setNegativeButton(R.string.settings_home_keep_editing, null)
                        .setPositiveButton(R.string.settings_home_discard) { _, _ -> finish() }
                        .show()
                }
            }
        })
    }

    private fun save(value: String) {
        HomePageSettings.save(this, value)
        Toast.makeText(this, R.string.home_url_saved, Toast.LENGTH_SHORT).show()
        finish()
    }
}
