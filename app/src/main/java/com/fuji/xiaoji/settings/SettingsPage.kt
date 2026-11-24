package com.fuji.xiaoji.settings

import android.content.res.Configuration
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.LayoutRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.fuji.xiaoji.R
import com.google.android.material.appbar.MaterialToolbar

/** 统一页面外壳；诊断页可复用布局而不引入业务权限拦截。 */
fun AppCompatActivity.showSettingsPage(
    @StringRes titleRes: Int,
    @LayoutRes contentLayoutRes: Int,
    onTitleLongClick: (() -> Unit)? = null,
) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    setContentView(R.layout.activity_settings_page)
    title = getString(titleRes)
    findViewById<MaterialToolbar>(R.id.settings_toolbar)
        .setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
    findViewById<TextView>(R.id.settings_toolbar_title).apply {
        setText(titleRes)
        if (onTitleLongClick != null) {
            setOnLongClickListener {
                onTitleLongClick()
                true
            }
        }
    }
    layoutInflater.inflate(contentLayoutRes, findViewById<FrameLayout>(R.id.settings_content), true)
    val root = findViewById<View>(R.id.settings_page_root)
    ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
        val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
            WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
        view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
        insets
    }
    WindowCompat.getInsetsController(window, root).apply {
        val light = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
        isAppearanceLightStatusBars = light
        isAppearanceLightNavigationBars = light
    }
    ViewCompat.requestApplyInsets(root)
}
