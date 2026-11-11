package com.fuji.xiaoji.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.AudioFocusRequest
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean
import timber.log.Timber

/** 一个播报只创建一个播放器；网络片段持续写入，结束后等播放头排空。 */
internal object StreamingTtsPlayback {
    suspend fun play(context: Context, tts: XfTtsClient, text: String, onStarted: () -> Unit) = coroutineScope {
        // 合成端限制整次音频为 8 MiB，队列不会无限增长，也不阻塞 OkHttp 回调线程。
        val audio = Channel<ByteArray>(Channel.UNLIMITED)
        val start = System.nanoTime()
        val producer = launch(Dispatchers.IO) {
            try {
                runInterruptible {
                    tts.synthesize(text, onAudio = { check(audio.trySend(it).isSuccess) { "播放已取消" } })
                }
                audio.close()
            } catch (error: Throwable) {
                audio.close(error)
                throw error
            }
        }
        try {
            withContext(Dispatchers.IO) {
                val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                val minimum = AudioTrack.getMinBufferSize(16000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                check(minimum > 0) { "流式播放器缓冲区配置失败：$minimum" }
                val bufferSize = maxOf(minimum, 16000) // 至少容纳 500ms，降低网络抖动影响。
                val track = AudioTrack.Builder().setAudioAttributes(attributes)
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(16000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(bufferSize).build()
                val manager = context.getSystemService(AudioManager::class.java)
                val focusLost = AtomicBoolean(false)
                val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attributes).setOnAudioFocusChangeListener({ change ->
                        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                            focusLost.set(true)
                            runCatching { track.pause() }
                        }
                    }, Handler(Looper.getMainLooper())).build()
                var total = 0L
                var playing = false
                var focusRequested = false
                suspend fun startPlayback() {
                    currentCoroutineContext().ensureActive()
                    check(!focusLost.get()) { "音频焦点已丢失" }
                    track.play()
                    playing = true
                    onStarted()
                    Timber.tag("WsTts").i("流式开始播放：elapsedMs=%d bufferedBytes=%d", (System.nanoTime() - start) / 1_000_000, total)
                }
                try {
                    check(track.state == AudioTrack.STATE_INITIALIZED) { "流式播放器初始化失败" }
                    withTimeout(180_000) {
                        for (chunk in audio) {
                            var offset = 0
                            while (offset < chunk.size) {
                                currentCoroutineContext().ensureActive()
                                check(!focusLost.get()) { "音频焦点已丢失" }
                                if (!focusRequested) {
                                    check(manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { "未取得音频焦点" }
                                    focusRequested = true
                                }
                                val written = track.write(chunk, offset, chunk.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                                check(written >= 0) { "流式音频写入失败：code=$written" }
                                offset += written
                                total += written
                                // 预缓冲约 500ms；缓冲区已满时也必须开始，避免等待写入死锁。
                                if (!playing && (total >= 16000 || written == 0 && total > 0)) startPlayback()
                                if (written == 0) delay(10)
                            }
                        }
                        check(total > 0 && total % 2 == 0L) { "合成音频为空或 PCM 长度无效" }
                        if (!playing) startPlayback() // 不足 500ms 的短句。
                        Timber.tag("WsTts").i("流式写入结束：bytes=%d underrunsBeforeDrain=%d", total, track.underrunCount)
                        withTimeout(total / 32 + 5_000) {
                            while ((track.playbackHeadPosition.toLong() and 0xffffffffL) < total / 2) {
                                check(!focusLost.get()) { "音频焦点已丢失" }
                                delay(20)
                            }
                        }
                        Timber.tag("WsTts").i("流式播放排空：bytes=%d underruns=%d", total, track.underrunCount)
                        delay(150)
                    }
                } finally {
                    runCatching { track.stop() }
                    track.release()
                    if (focusRequested) manager.abandonAudioFocusRequest(focus)
                }
            }
        } finally {
            audio.cancel()
            producer.cancelAndJoin()
        }
    }
}
