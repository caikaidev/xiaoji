package com.fuji.xiaoji.voice

import android.content.Context
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import timber.log.Timber

/**
 * 唤醒回应播报（如"在呢"）。首次用讯飞在线合成生成 PCM 并缓存到本地，之后直接播放缓存；
 * 合成失败（未联网、未开通合成）时退回提示音，提示音也不可用时直接进入听写。
 */
class ReplyPlayer(context: Context, private val tts: XfTtsClient, private val voice: String) {

    private val appContext = context.applicationContext
    private val cacheDir = File(context.filesDir, "voice_reply").apply { mkdirs() }
    private val playing = AtomicReference<Thread?>()

    /** 后台预先合成，避免第一次唤醒等网络。 */
    fun prefetch(text: String) {
        Thread({ runCatching { load(text) }.onFailure { Timber.w("Reply prefetch failed: %s", it.message) } },
            "xiaoji-reply-prefetch").start()
    }

    /** 播放回应，播完（或失败退回提示音后）回调 [onDone]，在播放线程回调。 */
    fun play(text: String, onDone: () -> Unit) {
        val worker = Thread({
            val current = Thread.currentThread()
            try {
                if (playing.get() !== current) return@Thread
                val pcm = load(text)
                if (playing.get() === current) playPcm(pcm)
            } catch (_: InterruptedException) {
                current.interrupt()
            } catch (error: Exception) {
                if (playing.get() === current) {
                    Timber.w(error, "唤醒回应播放失败，尝试提示音")
                    try {
                        beep()
                    } catch (_: InterruptedException) {
                        current.interrupt()
                    } catch (toneError: RuntimeException) {
                        Timber.w(toneError, "唤醒提示音不可用，继续听写")
                    }
                }
            } finally {
                if (playing.compareAndSet(current, null)) onDone()
            }
        }, "xiaoji-reply")
        playing.getAndSet(worker)?.interrupt()
        worker.start()
    }

    fun stop() {
        playing.getAndSet(null)?.interrupt()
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
        val (track) = createSpeechAudioTrack(appContext, AudioTrack.MODE_STATIC, pcm.size)
        try {
            if (Thread.currentThread().isInterrupted) return
            check(track.write(pcm, 0, pcm.size) == pcm.size) { "唤醒回应音频写入失败" }
            track.play()
            // 16k * 2 字节 = 32 字节/ms
            Thread.sleep(pcm.size / 32L + 80)
        } finally {
            track.release()
        }
    }

    private fun beep() {
        val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
        try {
            check(tone.startTone(ToneGenerator.TONE_PROP_BEEP, 150)) { "提示音启动失败" }
            Thread.sleep(250)
        } finally {
            tone.release()
        }
    }

    private fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
