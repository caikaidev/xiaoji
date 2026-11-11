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
    private val streamAndPlay: (suspend (String, () -> Unit) -> Unit)? = null,
    private val withPlayback: suspend (suspend () -> Unit) -> Unit = { it() },
) {
    private data class Item(val id: Long, val text: String, val valid: () -> Boolean)
    private val queue = Channel<Item>(8)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val worker: Job = scope.launch {
        for (item in queue) {
            try {
                check(item.valid()) { "指令已过期" }
                report(item.id, "正在合成", false)
                val pcm = if (streamAndPlay == null) synthesize(item.text) else byteArrayOf()
                currentCoroutineContext().ensureActive()
                check(streamAndPlay != null || pcm.isNotEmpty()) { "合成结果为空" }
                report(item.id, "等待音频播放权", false)
                withPlayback {
                    check(item.valid()) { "指令已过期" }
                    if (streamAndPlay == null) report(item.id, "正在播放", false)
                    kotlinx.coroutines.coroutineScope {
                        val validity = launch {
                            while (true) {
                                check(item.valid()) { "指令已过期" }
                                delay(100)
                            }
                        }
                        try {
                            if (streamAndPlay != null) streamAndPlay.invoke(item.text) { report(item.id, "正在播放", false) }
                            else play(pcm)
                        } finally { validity.cancel() }
                    }
                }
                report(item.id, "播放完成", true)
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                report(item.id, "播报失败：等待或播放超时", false)
            } catch (cancelled: CancellationException) {
                report(item.id, "播放已取消", false)
                throw cancelled
            } catch (error: Exception) {
                Timber.tag("WsTts").w(error, "播报失败：id=%d 原因=%s", item.id, error.message ?: error.javaClass.simpleName)
                report(item.id, "播报失败：${error.message ?: error.javaClass.simpleName}", false)
            }
        }
    }

    fun enqueue(id: Long, text: String, valid: () -> Boolean = { true }): Boolean =
        worker.isActive && queue.trySend(Item(id, text, valid)).isSuccess

    fun stop() {
        queue.cancel()
        scope.cancel()
    }

    companion object {
        fun create(context: android.content.Context, report: (Long, String, Boolean) -> Unit): ServerTtsPlayer {
            val config = VoiceConfig.fromBuild()
            val tts = XfTtsClient(OkHttpClient(), config)
            return ServerTtsPlayer(
                synthesize = { text -> kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                    check(config.isConfigured) { "尚未配置讯飞密钥" }
                    tts.synthesize(text)
                } },
                play = { pcm -> playPcm(context.applicationContext, pcm) },
                streamAndPlay = { text, onStarted ->
                    check(config.isConfigured) { "尚未配置讯飞密钥" }
                    StreamingTtsPlayback.play(context.applicationContext, tts, text, onStarted)
                },
                withPlayback = { block -> VoiceController.withServerPlayback(block) },
                report = report,
            )
        }

        private suspend fun playPcm(context: android.content.Context, pcm: ByteArray) = withContext(Dispatchers.IO) {
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(AudioCapture.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size).build()
            val audioManager = context.getSystemService(android.media.AudioManager::class.java)
            val focus = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener({ change ->
                    if (change == android.media.AudioManager.AUDIOFOCUS_LOSS || change == android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                        runCatching { track.pause() }
                }, android.os.Handler(android.os.Looper.getMainLooper())).build()
            try {
                check(audioManager.requestAudioFocus(focus) == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { "未取得音频焦点" }
                currentCoroutineContext().ensureActive()
                // 静态模式在首次写入前是 STATE_NO_STATIC_DATA，写入后才进入可播放状态。
                check(track.state != AudioTrack.STATE_UNINITIALIZED) { "播放器初始化失败：state=${track.state}" }
                val written = track.write(pcm, 0, pcm.size)
                check(written == pcm.size) { "音频写入失败：written=$written，expected=${pcm.size}" }
                check(track.state == AudioTrack.STATE_INITIALIZED) { "播放器写入后未就绪：state=${track.state}" }
                Timber.tag("WsTts").i("音频已就绪：bytes=%d state=%d", written, track.state)
                track.play()
                kotlinx.coroutines.withTimeout(pcm.size / 32L + 5_000) {
                    while (track.playbackHeadPosition < pcm.size / 2) delay(20)
                }
                // 留出扬声器尾音，避免恢复听写时采到播报末尾。
                delay(150)
            } finally {
                runCatching { track.stop() }
                track.release()
                audioManager.abandonAudioFocusRequest(focus)
            }
        }
    }
}
