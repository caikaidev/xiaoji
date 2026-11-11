package com.fuji.xiaoji.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import timber.log.Timber

/** 服务端播报独立于语音浮层；顺序播放、不缓存任意文本，服务停止时取消。 */
internal class ServerTtsPlayer(
    private val synthesize: suspend (String) -> ByteArray,
    private val play: suspend (ByteArray) -> Unit,
    private val report: (Long, String, Boolean) -> Unit,
) {
    private data class Item(val id: Long, val text: String)
    private val queue = Channel<Item>(8)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val worker: Job = scope.launch {
        for (item in queue) {
            try {
                report(item.id, "正在合成", false)
                val pcm = synthesize(item.text)
                currentCoroutineContext().ensureActive()
                check(pcm.isNotEmpty()) { "合成结果为空" }
                report(item.id, "正在播放", true)
                play(pcm)
                report(item.id, "播放完成", true)
            } catch (cancelled: CancellationException) {
                report(item.id, "播放已取消", false)
                throw cancelled
            } catch (error: Exception) {
                Timber.tag("WsTts").w("播报失败：id=%d 异常=%s", item.id, error.javaClass.simpleName)
                report(item.id, "播报失败：${error.javaClass.simpleName}", false)
            }
        }
    }

    fun enqueue(id: Long, text: String): Boolean = worker.isActive && queue.trySend(Item(id, text)).isSuccess

    fun stop() {
        queue.cancel()
        scope.cancel()
    }

    companion object {
        fun create(report: (Long, String, Boolean) -> Unit): ServerTtsPlayer {
            val config = VoiceConfig.fromBuild()
            val tts = XfTtsClient(OkHttpClient(), config)
            return ServerTtsPlayer(
                synthesize = { text -> withContext(Dispatchers.IO) {
                    check(config.isConfigured) { "尚未配置讯飞密钥" }
                    tts.synthesize(text)
                } },
                play = { pcm -> playPcm(pcm) },
                report = report,
            )
        }

        private suspend fun playPcm(pcm: ByteArray) = withContext(Dispatchers.IO) {
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(AudioCapture.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size).build()
            try {
                currentCoroutineContext().ensureActive()
                check(track.state == AudioTrack.STATE_INITIALIZED) { "播放器初始化失败" }
                check(track.write(pcm, 0, pcm.size) == pcm.size) { "音频写入失败" }
                track.play()
                delay(pcm.size / 32L + 80)
            } finally {
                runCatching { track.stop() }
                track.release()
            }
        }
    }
}
