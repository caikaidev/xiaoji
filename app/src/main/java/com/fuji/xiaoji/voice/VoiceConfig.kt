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
    /** 单个唤醒词或逗号分隔的词表，保留旧配置 key。 */
    val keyword: String,
    /** 唤醒门限，越大越不容易误唤醒，也越难唤醒。 */
    val wakeThreshold: Int,
    /** 系统降噪（NoiseSuppressor）。 */
    val noiseSuppressor: Boolean = true,
    /** 回声消除（AcousticEchoCanceler），手机自己在放声音（提示音、音乐、导航播报）时有用。 */
    val echoCanceler: Boolean = true,
    /** 自动增益（AutomaticGainControl），会放大底噪，默认关闭。 */
    val autoGain: Boolean = false,
    /** 唤醒后的语音回应。 */
    val replyText: String = "",
    /** 在线合成发音人。 */
    val ttsVoice: String = "xiaoyan",
    /** 听写后端点：说完后静音多久（毫秒）判定为说完，讯飞取值 1000–10000。 */
    val iatVadEos: Int = 1000,
    val smartTtsVoice: String = "",
) {
    val keywordLabel: String get() = WakeText.parseKeywords(keyword)
        .joinToString("或") { "“$it”" }.ifEmpty { "（未配置）" }

    val isConfigured: Boolean get() = appId.isNotBlank() && apiKey.isNotBlank() && apiSecret.isNotBlank()

    /** 构建时注入的原始值里带了空白 / 引号（已自动去除），用于提示配置问题。 */
    var trimmedKeys: List<String> = emptyList()
        private set

    /**
     * 调试用的配置摘要：AppID 与能力 ID 完整显示，APIKey / APISecret 只显示首尾各 4 位和长度，
     * 用来核对构建注入的值是否正确，不会泄露完整密钥。
     */
    fun debugSummary(): String = buildString {
        appendLine("AppID：${appId.ifEmpty { "（空）" }}（长度 ${appId.length}）")
        appendLine("APIKey：${mask(apiKey)}")
        appendLine("APISecret：${mask(apiSecret)}")
        appendLine("唤醒能力 ID：$wakeAbility")
        appendLine("唤醒词：$keywordLabel，门限 $wakeThreshold")
        append(if (replyText.isBlank()) "回应：关闭（只显示动画）" else "回应：$replyText（发音人 $ttsVoice）")
        append("，说完判定 ${iatVadEos}ms")
        if (trimmedKeys.isNotEmpty()) {
            append("\n注意：${trimmedKeys.joinToString("、")} 的配置值带有空格、换行或引号，已自动去除")
        }
    }

    companion object {
        /** 只保留首尾各 4 位：`2f2e…614f（长度 32）`；过短的值全部打码。 */
        fun mask(value: String): String = when {
            value.isEmpty() -> "（空）"
            value.length <= 8 -> "*".repeat(value.length) + "（长度 ${value.length}）"
            else -> "${value.take(4)}…${value.takeLast(4)}（长度 ${value.length}）"
        }

        /** 去掉首尾空白和成对引号（CI Secret 粘贴时常带换行）。 */
        fun clean(value: String): String = value.trim().removeSurrounding("\"").removeSurrounding("'").trim()

        fun fromBuild(): VoiceConfig {
            val raw = linkedMapOf(
                "AppID" to BuildConfig.IFLYTEK_APP_ID,
                "APIKey" to BuildConfig.IFLYTEK_API_KEY,
                "APISecret" to BuildConfig.IFLYTEK_API_SECRET,
            )
            val cleaned = raw.mapValues { clean(it.value) }
            return build(cleaned.getValue("AppID"), cleaned.getValue("APIKey"), cleaned.getValue("APISecret")).apply {
                trimmedKeys = raw.keys.filter { raw[it] != cleaned[it] }
            }
        }

        private fun build(appId: String, apiKey: String, apiSecret: String) = VoiceConfig(
            appId = appId,
            apiKey = apiKey,
            apiSecret = apiSecret,
            wakeAbility = BuildConfig.IFLYTEK_WAKE_ABILITY,
            keyword = BuildConfig.VOICE_KEYWORD,
            wakeThreshold = BuildConfig.VOICE_WAKE_THRESHOLD,
            noiseSuppressor = BuildConfig.VOICE_NOISE_SUPPRESSOR,
            echoCanceler = BuildConfig.VOICE_ECHO_CANCELER,
            autoGain = BuildConfig.VOICE_AUTO_GAIN,
            replyText = BuildConfig.VOICE_REPLY_TEXT,
            ttsVoice = BuildConfig.VOICE_TTS_VOICE,
            iatVadEos = BuildConfig.VOICE_IAT_VAD_EOS,
            smartTtsVoice = clean(BuildConfig.VOICE_SMART_TTS_VOICE),
        )
    }
}

