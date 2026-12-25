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
import com.iflytek.aikit.core.LogLvl
import timber.log.Timber
import java.io.File

/**
 * 讯飞 AIKit 语音唤醒（ivw）封装。
 *
 * 除回调外，所有方法都应在同一个线程（[VoiceController] 的 voice 线程）调用；
 * SDK 回调线程不确定，统一经 [Callback] 交给调用方切回 voice 线程处理。
 */
class AikitEngine(private val config: VoiceConfig, private val callback: Callback) {

    interface Callback {
        /** 授权结果：code == 0 为成功。 */
        fun onAuth(code: Int)
        fun onWake(result: WakeText.WakeResult)
        fun onEngineError(code: Int, message: String)
    }

    private var initialized = false
    @Volatile private var authorized = false
    private var wakeHandle: AiHandle? = null
    private var wakeFirstFrame = true
    private var keywordLoaded = false
    private var wakeEngineReleased = false

    val isWaking: Boolean get() = wakeHandle != null

    /** 初始化 SDK，结果通过 [Callback.onAuth] 返回。首次需要联网激活授权。 */
    fun init(context: Context, workDir: File) {
        val helper = AiHelper.getInst()
        if (initialized) {
            if (authorized) {
                callback.onAuth(0)
                return
            }
            // 上次授权失败（如网络不通），反初始化后重试
            runCatching { helper.unInit() }.onFailure { Timber.w(it, "AIKit unInit failed") }
            initialized = false
        }
        helper.registerListener(AuthListener { type: ErrType, code: Int ->
            Timber.i("AIKit auth: type=%s code=%d", type, code)
            authorized = code == 0
            callback.onAuth(code)
        })
        helper.registerListener(config.wakeAbility, wakeListener)
        // SDK 自身日志写到应用日志旁边（Android/data/<包名>/files/logs/aikit），release 包也能导出排查
        context.getExternalFilesDir(null)?.let { dir ->
            val logFile = File(dir, "logs/aikit/aee.log").apply { parentFile?.mkdirs() }
            val ret = runCatching { helper.setLogInfo(LogLvl.DEBUG, 1, logFile.absolutePath) }.getOrDefault(-1)
            Timber.i("AIKit log -> %s (%d)", logFile, ret)
        }
        val params = BaseLibrary.Params.builder()
            .appId(config.appId)
            .apiKey(config.apiKey)
            .apiSecret(config.apiSecret)
            .workDir(workDir.absolutePath + "/")
            // 不指定 resDir 时 SDK 会把 assets/aikit_resources 再拷一份到 files/aikit_resources，指向已拷好的目录避免重复占用
            .resDir(workDir.absolutePath + "/")
            .ability(config.wakeAbility)
            .build()
        helper.initEntry(context.applicationContext, params)
        initialized = true
    }

    /** 授权成功后加载唤醒词，返回 null 表示成功，否则为错误描述。 */
    fun loadKeyword(keywordFile: File): String? {
        val helper = AiHelper.getInst()
        val keyword = AiRequest.builder().customText(KEY_WORD, keywordFile.absolutePath, 0).build()
        var ret = helper.loadData(config.wakeAbility, keyword)
        if (ret != 0) return "加载唤醒词失败（$ret）"
        ret = helper.specifyDataSet(config.wakeAbility, KEY_WORD, intArrayOf(0))
        if (ret != 0) return "指定唤醒词失败（$ret）"
        keywordLoaded = true
        Timber.i("Keyword loaded from %s", keywordFile)
        return null
    }

    /** 启动唤醒会话；返回 null 表示成功，否则为错误描述（含 SDK 错误码）。 */
    fun startWake(threshold: Int = config.wakeThreshold): String? {
        if (wakeHandle != null) return null
        // 每次开会话前重新指定唤醒词：只在加载时指定一次的话，之后的会话常常只剩资源自带的"你好小迪"
        if (keywordLoaded) {
            val ret = AiHelper.getInst().specifyDataSet(config.wakeAbility, KEY_WORD, intArrayOf(0))
            if (ret != 0) Timber.w("Specify keyword before start failed (%d)", ret)
        }
        val thresholds = WakeText.buildThresholdParam(config.keyword, threshold)
        Timber.i("Wake thresholds: %s", thresholds)
        val request = AiRequest.builder()
            .param("wdec_param_nCmThreshold", thresholds)
            .param("gramLoad", true)
            .build()
        val handle = AiHelper.getInst().start(config.wakeAbility, request, null)
        if (!handle.isSuccess) {
            Timber.w("Wake session start failed: %d", handle.code)
            return "启动唤醒失败（${handle.code}）"
        }
        wakeHandle = handle
        wakeFirstFrame = true
        Timber.d("Wake session started")
        return null
    }

    fun stopWake() {
        val handle = wakeHandle ?: return
        wakeHandle = null
        val ret = AiHelper.getInst().end(handle)
        if (ret != 0) Timber.w("Wake session end failed (%d)", ret) else Timber.d("Wake session ended")
    }

    /**
     * 唤醒会话反复启动失败时的兜底：反初始化唤醒引擎释放残留会话，再重新初始化并加载唤醒词。
     * 返回 null 表示成功，否则为错误描述。
     */
    fun resetWake(keywordFile: File, prepare: (() -> Unit)? = null): String? {
        stopWake()
        val helper = AiHelper.getInst()
        val unInit = if (wakeEngineReleased) 0 else runCatching { helper.engineUnInit(config.wakeAbility) }.getOrDefault(-1)
        wakeEngineReleased = unInit == 0
        keywordLoaded = false
        if (prepare != null) {
            if (unInit != 0) return "反初始化唤醒引擎失败（$unInit）"
            // 只有释放旧引擎后才重写词表和删除旧的编译缓存。
            runCatching { prepare() }.onFailure {
                Timber.e(it, "Prepare changed wake resources failed")
                return "更新唤醒词失败：${it.message}"
            }
        }
        val init = runCatching { helper.engineInit(config.wakeAbility) }.getOrDefault(-1)
        if (init == 0) wakeEngineReleased = false
        Timber.w("Wake engine reset: unInit=%d init=%d", unInit, init)
        if (prepare != null && init != 0) return "初始化唤醒引擎失败（$init）"
        return loadKeyword(keywordFile)
    }

    /** 把一块录音写入唤醒会话。返回非 null 表示写入失败。 */
    fun write(pcm: ByteArray): String? {
        val handle = wakeHandle ?: return null
        val status = if (wakeFirstFrame) AiStatus.BEGIN else AiStatus.CONTINUE
        wakeFirstFrame = false
        val audio = AiAudio.get(KEY_AUDIO).encoding(AiAudio.ENCODING_PCM).data(pcm).status(status).valid()
        val ret = AiHelper.getInst().write(AiRequest.builder().payload(audio).build(), handle)
        return if (ret != 0) "唤醒写入失败（$ret）" else null
    }

    private val wakeListener = object : AiListener {
        override fun onResult(handleId: Int, outputs: List<AiResponse>?, usrContext: Any?) {
            if (outputs.isNullOrEmpty()) return
            val values = outputs.map { it.key to WakeText.decode(it.value ?: ByteArray(0)) }
            Timber.i("Wake result: %s", values.joinToString(";") { "${it.first}=${it.second}" })
            val parsed = values.map { WakeText.parseWake(it.second) }
            callback.onWake(parsed.firstOrNull { it.keyword != null || it.score != null } ?: parsed.first())
        }

        override fun onEvent(handleId: Int, event: Int, outputs: List<AiResponse>?, usrContext: Any?) {
            Timber.d("Wake event: %d", event)
        }

        override fun onError(handleId: Int, err: Int, msg: String?, usrContext: Any?) {
            Timber.w("Wake error: %d %s", err, msg)
            callback.onEngineError(err, msg.orEmpty())
        }
    }

    companion object {
        private const val KEY_WORD = "key_word"
        private const val KEY_AUDIO = "wav"
    }
}

