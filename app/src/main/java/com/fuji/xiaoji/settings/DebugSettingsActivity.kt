package com.fuji.xiaoji.settings

import com.fuji.xiaoji.SettingsActivity

/** 复用设置列表，调试入口只显示排查与联调项目。 */
class DebugSettingsActivity : SettingsActivity() {
    override val debugSettingsOnly = true
}
