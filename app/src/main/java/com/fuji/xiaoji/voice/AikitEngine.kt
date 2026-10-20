package com.fuji.xiaoji.voice

import android.content.Context
import com.iflytek.aikit.core.AiAudio
import com.iflytek.aikit.core.AiHandle
import com.iflytek.aikit.core.AiHelper
import com.iflytek.aikit.core.AiListener
import com.iflytek.aikit.core.AiRequest
import com.iflytek.aikit.core.AiResponse
import com.iflytek.aikit.core.AiStatus
import com.iflytek.aikit.core.AuthListener
import com.iflytek.aikit.core.BaseLibrary
import com.iflytek.aikit.core.ErrType
import timber.log.Timber
import java.io.File

/**
 * 讯飞 AIKit 封装：语音唤醒（ivw）+ 离线命令词（esr）。
 *
 * 除回调外，所有方法都应在同一个线程（[VoiceController] 的 voice 线程）调用；
 * SDK 回调线程不确定，统一经 [Callback] 交给调用方切回 voice 线程处理。
 */
class AikitEngine(private val config: VoiceConfig, private val callback: Callback) {

    interface Callback {
        /** 授权结果：code == 0 为成功。 */
        fun onAuth(code: Int)
        fun onWake(raw: String)
        fun onCommand(text: String)
        /** 命令词会话结束但没有结果。 */
        fun onCommandEnd()
        fun onEngineError(ability: String, code: Int, message: String)
    }

    private var initialized = false
    private var wakeHandle: AiHandle? = null
    private var esrHandle: AiHandle? = null
    private var wakeFirstFrame = true
    private var esrFirstFrame = true

    val isWaking: Boolean get() = wakeHandle != null
    val isListening: Boolean get() = esrHandle != null

    /** 初始化 SDK，结果通过 [Callback.onAuth] 返回。首次需要联网激活授权。 */
    fun init(context: Context, workDir: File) {
        if (initialized) {
            callback.onAuth(0)
            return
        }
        val helper = AiHelper.getInst()
        helper.registerListener(AuthListener { type: ErrType, code: Int ->
            Timber.i("AIKit auth: type=%s code=%d", type, code)
            callback.onAuth(code)
        })
        helper.registerListener(config.wakeAbility, wakeListener)
        helper.registerListener(config.esrAbility, esrListener)
        val params = BaseLibrary.Params.builder()
            .appId(config.appId)
            .apiKey(config.apiKey)
            .apiSecret(config.apiSecret)
            .workDir(workDir.absolutePath + "/")
            // 不指定 resDir 时 SDK 会把 assets/aikit_resources 再拷一份到 files/aikit_resources，指向已拷好的目录避免重复占用
            .resDir(workDir.absolutePath + "/")
            .ability("${config.wakeAbility};${config.esrAbility}")
            .build()
        helper.initEntry(context.applicationContext, params)
        initialized = true
    }

    /** 授权成功后加载唤醒词与命令词，返回 null 表示成功，否则为错误描述。 */
    fun loadData(keywordFile: File, fsaFile: File): String? {
        val helper = AiHelper.getInst()
        val keyword = AiRequest.builder().customText(KEY_WORD, keywordFile.absolutePath, 0).build()
        var ret = helper.loadData(config.wakeAbility, keyword)
        if (ret != 0) return "加载唤醒词失败（$ret）"
        ret = helper.specifyDataSet(config.wakeAbility, KEY_WORD, intArrayOf(0))
        if (ret != 0) return "指定唤醒词失败（$ret）"

        val fsa = AiRequest.builder().customText(KEY_FSA, fsaFile.absolutePath, 0).build()
        ret = helper.loadData(config.esrAbility, fsa)
        if (ret != 0) return "加载命令词失败（$ret）"
        ret = helper.specifyDataSet(config.esrAbility, KEY_FSA, intArrayOf(0))
        if (ret != 0) return "指定命令词失败（$ret）"
        return null
    }

    fun startWake(): String? {
        if (wakeHandle != null) return null
        val request = AiRequest.builder()
            .param("wdec_param_nCmThreshold", "0 0:${config.wakeThreshold}")
            .param("gramLoad", true)
            .build()
        val handle = AiHelper.getInst().start(config.wakeAbility, request, null)
        if (!handle.isSuccess) return "启动唤醒失败（${handle.code}）"
        wakeHandle = handle
        wakeFirstFrame = true
        Timber.d("Wake session started")
        return null
    }

    fun stopWake() {
        val handle = wakeHandle ?: return
        wakeHandle = null
        val ret = AiHelper.getInst().end(handle)
        Timber.d("Wake session ended (%d)", ret)
    }

    fun startListen(): String? {
        if (esrHandle != null) return null
        val request = AiRequest.builder()
            .param("languageType", 0)
            .param("vadOn", true)
            .param("vadLinkOn", false)
            .param("vadEndGap", config.esr.vadEndGap)
            .param("vadSpeechEnd", config.esr.vadSpeechEnd)
            .param("vadResponsetime", config.esr.vadResponseTime)
            .param("beamThreshold", config.esr.beamThreshold)
            .param("hisGramThreshold", config.esr.hisGramThreshold)
            .build()
        val handle = AiHelper.getInst().start(config.esrAbility, request, null)
        if (!handle.isSuccess) return "启动命令词识别失败（${handle.code}）"
        esrHandle = handle
        esrFirstFrame = true
        Timber.d("ESR session started")
        return null
    }

    fun stopListen() {
        val handle = esrHandle ?: return
        esrHandle = null
        val ret = AiHelper.getInst().end(handle)
        Timber.d("ESR session ended (%d)", ret)
    }

    /** 把一块录音写入当前会话（唤醒或命令词）。返回非 null 表示写入失败。 */
    fun write(pcm: ByteArray): String? {
        wakeHandle?.let { handle ->
            val status = if (wakeFirstFrame) AiStatus.BEGIN else AiStatus.CONTINUE
            wakeFirstFrame = false
            val ret = AiHelper.getInst().write(audioRequest(KEY_WAKE_AUDIO, pcm, status), handle)
            if (ret != 0) return "唤醒写入失败（$ret）"
        }
        esrHandle?.let { handle ->
            val status = if (esrFirstFrame) AiStatus.BEGIN else AiStatus.CONTINUE
            esrFirstFrame = false
            var ret = AiHelper.getInst().write(audioRequest(KEY_ESR_AUDIO, pcm, status), handle)
            if (ret != 0) return "命令词写入失败（$ret）"
            // 命令词需要主动 read 才会触发 onResult
            ret = AiHelper.getInst().read(config.esrAbility, handle)
            if (ret != 0) return "命令词读取失败（$ret）"
        }
        return null
    }

    private fun audioRequest(key: String, pcm: ByteArray, status: AiStatus): AiRequest {
        val audio = AiAudio.get(key).encoding(AiAudio.ENCODING_PCM).data(pcm).status(status).valid()
        return AiRequest.builder().payload(audio).build()
    }

    private val wakeListener = object : AiListener {
        override fun onResult(handleId: Int, outputs: List<AiResponse>?, usrContext: Any?) {
            val raw = outputs.orEmpty().joinToString(";") { "${it.key}=${VoiceText.decode(it.value ?: ByteArray(0))}" }
            Timber.i("Wake result: %s", raw)
            if (outputs.isNullOrEmpty()) return
            callback.onWake(raw)
        }

        override fun onEvent(handleId: Int, event: Int, outputs: List<AiResponse>?, usrContext: Any?) {
            Timber.d("Wake event: %d", event)
        }

        override fun onError(handleId: Int, err: Int, msg: String?, usrContext: Any?) {
            Timber.w("Wake error: %d %s", err, msg)
            callback.onEngineError(config.wakeAbility, err, msg.orEmpty())
        }
    }

    private val esrListener = object : AiListener {
        override fun onResult(handleId: Int, outputs: List<AiResponse>?, usrContext: Any?) {
            val byKey = outputs.orEmpty().associate { it.key to VoiceText.decode(it.value ?: ByteArray(0)) }
            if (byKey.isEmpty()) return
            Timber.d("ESR result keys=%s", byKey.keys)
            // plain 为最终结果；pgs 为中间结果，忽略
            val raw = byKey["plain"] ?: byKey["readable"] ?: return
            Timber.i("ESR result: %s", raw)
            val text = VoiceText.extractSentence(raw)
            if (text.isBlank()) callback.onCommandEnd() else callback.onCommand(text)
        }

        override fun onEvent(handleId: Int, event: Int, outputs: List<AiResponse>?, usrContext: Any?) {
            Timber.d("ESR event: %d", event)
            if (event == EVENT_END || event == EVENT_TIMEOUT) callback.onCommandEnd()
        }

        override fun onError(handleId: Int, err: Int, msg: String?, usrContext: Any?) {
            Timber.w("ESR error: %d %s", err, msg)
            callback.onEngineError(config.esrAbility, err, msg.orEmpty())
        }
    }

    companion object {
        private const val KEY_WORD = "key_word"
        private const val KEY_FSA = "FSA"
        private const val KEY_WAKE_AUDIO = "wav"
        private const val KEY_ESR_AUDIO = "audio"
        private const val EVENT_END = 2
        private const val EVENT_TIMEOUT = 3
    }
}
