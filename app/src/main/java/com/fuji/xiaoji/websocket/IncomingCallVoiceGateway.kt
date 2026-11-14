package com.fuji.xiaoji.websocket

import android.content.Context
import android.provider.Settings
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.phone.IncomingCallSessionRegistry
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import timber.log.Timber

/**
 * 复用 HTTP /stt → WS 指令通道。只上传回答文本和临时 callSessionId，
 * 不传号码或联系人；执行必须同时通过本地来电状态和明确同意校验。
 */
class IncomingCallVoiceGateway(context: Context, private val onStatus: (String) -> Unit) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stt = ServerSttClient()
    private var pending: String? = null
    private var job: Job? = null

    fun submit(callId: String, text: String) {
        if (text.isBlank()) { onStatus("未识别到回答，保留人工接听"); return }
        stop()
        val requestId = UUID.randomUUID().toString()
        if (!IncomingCallSessionRegistry.attachRequest(callId, requestId, text)) {
            onStatus("来电已结束，丢弃识别文本")
            return
        }
        pending = requestId
        val tracker = VoiceRequestTracker.shared
        tracker.begin(requestId)
        job = scope.launch {
            try {
                val equipCode = Settings.Secure.getString(
                    app.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
                // 电话强制携带 requestId，无论普通业务是否启用关联字段。
                stt.submitCancellable(BuildConfig.HTTP_URL, equipCode,
                    BuildConfig.VERSION_NAME, text, requestId,
                    includeRequestId = true, callSessionId = callId)
                tracker.submitted(requestId, correlated = true)
                onStatus("语音已上报，等待服务端 WS 接听决定")
                withTimeout(12_000L) { tracker.awaitReceipt(requestId) }
            } catch (timeout: TimeoutCancellationException) {
                tracker.cancel(requestId, "timeout")
                onStatus("接听决策超时，可使用人工接听")
            } catch (cancel: CancellationException) {
                tracker.cancel(requestId)
                throw cancel
            } catch (error: Exception) {
                tracker.cancel(requestId, "failed")
                Timber.w("Incoming call STT request failed: %s", error.javaClass.simpleName)
                onStatus("识别上报失败，可使用人工接听")
            }
        }
    }

    fun stop() {
        pending?.let { VoiceRequestTracker.shared.cancel(it, includeReceived = true) }
        pending = null
        job?.cancel()
        job = null
    }

    fun close() {
        stop()
        scope.cancel()
    }
}
