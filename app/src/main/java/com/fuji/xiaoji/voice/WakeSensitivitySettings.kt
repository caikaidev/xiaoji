package com.fuji.xiaoji.voice

import android.content.Context
import com.fuji.xiaoji.BuildConfig

object WakeSensitivitySettings {
    private const val KEY = "wake_threshold"

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences("voice_session", Context.MODE_PRIVATE)

    fun selected(context: Context): WakeSensitivity = WakeSensitivity.fromThreshold(
        preferences(context).getInt(KEY, BuildConfig.VOICE_WAKE_THRESHOLD)
    )

    internal fun save(context: Context, value: WakeSensitivity) {
        preferences(context).edit().putInt(KEY, value.threshold).apply()
    }
}
