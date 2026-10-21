package com.fuji.xiaoji.assistant

import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.voice.VoiceConfig

/**
 * 大模型配置，构建时注入（见 app/build.gradle.kts 的 xiaoji.gemini.*），密钥不进仓库。
 */
data class AssistantConfig(
    val geminiApiKey: String,
    val geminiModel: String,
    val geminiBaseUrl: String,
) {
    val isConfigured: Boolean get() = geminiApiKey.isNotBlank()

    fun debugSummary(): String =
        "大模型：Gemini ${geminiModel}，Key ${VoiceConfig.mask(geminiApiKey)}\n地址：$geminiBaseUrl"

    companion object {
        fun fromBuild() = AssistantConfig(
            geminiApiKey = VoiceConfig.clean(BuildConfig.GEMINI_API_KEY),
            geminiModel = VoiceConfig.clean(BuildConfig.GEMINI_MODEL).ifEmpty { "gemini-3.8-flash" },
            geminiBaseUrl = VoiceConfig.clean(BuildConfig.GEMINI_BASE_URL).ifEmpty { "https://generativelanguage.googleapis.com" },
        )
    }
}
