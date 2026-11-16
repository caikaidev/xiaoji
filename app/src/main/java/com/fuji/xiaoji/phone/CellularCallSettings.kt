package com.fuji.xiaoji.phone

import android.content.Context

/** 来电时自动启动短时 IAT，并在匹配明确口令后请求接听。 */
object CellularCallSettings {
    private const val PREFS = "cellular_call_settings"
    private const val KEY = "auto_voice_answer"

    fun autoVoiceAnswer(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, true)

    fun setAutoVoiceAnswer(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, value).apply()
    }
}
