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

    companion object {
        fun fromBuild() = VoiceConfig(
            appId = BuildConfig.IFLYTEK_APP_ID,
            apiKey = BuildConfig.IFLYTEK_API_KEY,
            apiSecret = BuildConfig.IFLYTEK_API_SECRET,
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
