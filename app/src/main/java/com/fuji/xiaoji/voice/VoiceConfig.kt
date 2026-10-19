package com.fuji.xiaoji.voice

import com.fuji.xiaoji.BuildConfig

/**
 * 语音配置。讯飞密钥在构建时从 local.properties / 环境变量注入（见 app/build.gradle.kts），不进仓库。
 */
data class VoiceConfig(
    val appId: String,
    val apiKey: String,
    val apiSecret: String,
    val wakeAbility: String,
    val esrAbility: String,
    val keyword: String,
    /** 唤醒门限，越大越不容易误唤醒，也越难唤醒。 */
    val wakeThreshold: Int,
) {
    val isConfigured: Boolean get() = appId.isNotBlank() && apiKey.isNotBlank() && apiSecret.isNotBlank()

    companion object {
        fun fromBuild() = VoiceConfig(
            appId = BuildConfig.IFLYTEK_APP_ID,
            apiKey = BuildConfig.IFLYTEK_API_KEY,
            apiSecret = BuildConfig.IFLYTEK_API_SECRET,
            wakeAbility = BuildConfig.IFLYTEK_WAKE_ABILITY,
            esrAbility = BuildConfig.IFLYTEK_ESR_ABILITY,
            keyword = BuildConfig.VOICE_KEYWORD,
            wakeThreshold = BuildConfig.VOICE_WAKE_THRESHOLD,
        )
    }
}
