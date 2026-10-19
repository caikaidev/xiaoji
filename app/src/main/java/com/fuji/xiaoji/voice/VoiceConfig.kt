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
    /** 系统降噪（NoiseSuppressor）。 */
    val noiseSuppressor: Boolean = true,
    /** 回声消除（AcousticEchoCanceler），手机自己在放声音（提示音、音乐、导航播报）时有用。 */
    val echoCanceler: Boolean = true,
    /** 自动增益（AutomaticGainControl），会放大底噪，默认关闭。 */
    val autoGain: Boolean = false,
    val esr: EsrParams = EsrParams(),
) {
    /** 离线命令词会话参数，含义与取值范围见讯飞文档"离线命令词识别 Android SDK"。 */
    data class EsrParams(
        /** 断句间隔，0–100，中文建议 60。 */
        val vadEndGap: Int = 60,
        /** VAD 后端点，越大越不容易把停顿当成说完。 */
        val vadSpeechEnd: Int = 80,
        /** VAD 前端点。 */
        val vadResponseTime: Int = 1000,
        /** 解码 beam 门限，0–100，中文建议 20。 */
        val beamThreshold: Int = 20,
        /** 语法门限，1–10000，建议 3000。 */
        val hisGramThreshold: Int = 3000,
    )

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
        appendLine("能力 ID：唤醒 $wakeAbility / 命令词 $esrAbility")
        append("唤醒词：$keyword，门限 $wakeThreshold")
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
            esrAbility = BuildConfig.IFLYTEK_ESR_ABILITY,
            keyword = BuildConfig.VOICE_KEYWORD,
            wakeThreshold = BuildConfig.VOICE_WAKE_THRESHOLD,
            noiseSuppressor = BuildConfig.VOICE_NOISE_SUPPRESSOR,
            echoCanceler = BuildConfig.VOICE_ECHO_CANCELER,
            autoGain = BuildConfig.VOICE_AUTO_GAIN,
            esr = EsrParams(
                vadEndGap = BuildConfig.ESR_VAD_END_GAP,
                vadSpeechEnd = BuildConfig.ESR_VAD_SPEECH_END,
                vadResponseTime = BuildConfig.ESR_VAD_RESPONSE_TIME,
                beamThreshold = BuildConfig.ESR_BEAM_THRESHOLD,
                hisGramThreshold = BuildConfig.ESR_HIS_GRAM_THRESHOLD,
            ),
        )
    }
}
