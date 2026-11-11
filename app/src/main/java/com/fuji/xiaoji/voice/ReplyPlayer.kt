package com.fuji.xiaoji.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import java.io.File
import java.security.MessageDigest
import timber.log.Timber

/**
 * 唤醒回应播报（如"在呢"）。首次用讯飞在线合成生成 PCM 并缓存到本地，之后直接播放缓存；
 * 合成失败（未联网、未开通合成）时退回提示音，保证用户总能感知到被唤醒。
 */
class ReplyPlayer(context: Context, private val tts: XfTtsClient, private val voice: String) {

    private val cacheDir = File(context.filesDir, "voice_reply").apply { mkdirs() }
    @Volatile private var track: AudioTrack? = null
    @Volatile private var playing: Thread? = null

    /** 后台预先合成，避免第一次唤醒等网络。 */
    fun prefetch(text: String) {
        Thread({ runCatching { load(text) }.onFailure { Timber.w("Reply prefetch failed: %s", it.message) } },
            "xiaoji-reply-prefetch").start()
    }

    /** 播放回应，播完（或失败退回提示音后）回调 [onDone]，在播放线程回调。 */
    fun play(text: String, onDone: () -> Unit) {
        stop()
        playing = Thread({
            val pcm = runCatching { load(text) }
                .onFailure { Timber.w("Reply synth failed, fallback to beep: %s", it.message) }
                .getOrNull()
            if (pcm != null && !Thread.currentThread().isInterrupted) playPcm(pcm) else beep()
            if (!Thread.currentThread().isInterrupted) onDone()
        }, "xiaoji-reply").apply { start() }
    }

    fun stop() {
        playing?.interrupt()
        playing = null
        track?.let { runCatching { it.pause(); it.flush(); it.release() } }
        track = null
    }

    @Synchronized
    private fun load(text: String): ByteArray {
        // 语速变化后重新合成，避免继续播放旧语速的缓存。
        val file = File(cacheDir, "${md5("$voice|${tts.cacheProfile}|$text")}.pcm")
        if (file.exists() && file.length() > 0) return file.readBytes()
        val pcm = tts.synthesize(text)
        require(pcm.isNotEmpty()) { "合成结果为空" }
        file.writeBytes(pcm)
        return pcm
    }

    private fun playPcm(pcm: ByteArray) {
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(AudioCapture.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size)
            .build()
        track = t
        try {
            t.write(pcm, 0, pcm.size)
            t.play()
            // 16k * 2 字节 = 32 字节/ms
            Thread.sleep(pcm.size / 32L + 80)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            runCatching { t.release() }
            if (track === t) track = null
        }
    }

    private fun beep() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
            Thread.sleep(250)
            tone.release()
        }.onFailure { if (it is InterruptedException) Thread.currentThread().interrupt() }
    }

    private fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
