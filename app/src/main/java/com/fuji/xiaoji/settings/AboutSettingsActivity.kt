package com.fuji.xiaoji.settings

import android.os.Bundle
import android.view.View
import android.widget.TextView
import com.fuji.foundation.update.UpdateManager
import com.fuji.xiaoji.AppHostActivity
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.R
import com.google.android.material.button.MaterialButton

class AboutSettingsActivity : AppHostActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (permissionGateBlocked) return
        showSettingsPage(R.string.settings_about_title, R.layout.settings_about)
        findViewById<TextView>(R.id.settings_about_version).text =
            getString(R.string.settings_version_summary, BuildConfig.VERSION_NAME)
        if (BuildConfig.PRODUCTION) {
            findViewById<View>(R.id.app_build_info_title).visibility = View.GONE
            findViewById<View>(R.id.app_build_info).visibility = View.GONE
        } else {
            findViewById<TextView>(R.id.app_build_info).text = getString(
                R.string.app_build_info_format,
                BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, BuildConfig.BUILD_TYPE,
                BuildConfig.BUILD_TIME, BuildConfig.BUILD_ID, BuildConfig.BUILD_COMMIT,
            )
        }
        findViewById<MaterialButton>(R.id.check_update).setOnClickListener {
            UpdateManager.checkAndPrompt(this, silent = false)
        }
    }
}
