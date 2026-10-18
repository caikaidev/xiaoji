package com.fuji.foundation.update

import android.content.Context

/** 检测地址的本地覆盖值；未覆盖时使用 [UpdateConfig.urlProvider] / [UpdateConfig.defaultUrl]。 */
object UpdatePreferences {
    private const val PREFS_NAME = "foundation_update"
    private const val KEY_URL_OVERRIDE = "url_override"

    fun getUrlOverride(context: Context): String? =
        prefs(context).getString(KEY_URL_OVERRIDE, null)?.takeIf { it.isNotBlank() }

    /** 传空字符串恢复默认地址。 */
    fun setUrlOverride(context: Context, url: String) {
        prefs(context).edit().putString(KEY_URL_OVERRIDE, url.trim()).apply()
    }

    fun resolveUrl(context: Context, config: UpdateConfig): String =
        (if (config.allowUrlOverride) getUrlOverride(context) else null)
            ?: config.urlProvider?.invoke(context)?.trim()?.takeIf { it.isNotEmpty() }
            ?: config.defaultUrl.trim()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
