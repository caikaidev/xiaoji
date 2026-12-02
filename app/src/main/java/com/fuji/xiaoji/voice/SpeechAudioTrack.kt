package com.fuji.xiaoji.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import timber.log.Timber

/** 部分车机暂时无法分配助手音轨，仅在创建失败时尝试媒体音轨。 */
internal fun createSpeechAudioTrack(context: Context, mode: Int, bufferBytes: Int): Pair<AudioTrack, AudioAttributes> {
    fun build(usage: Int): Pair<AudioTrack, AudioAttributes> {
        val attributes = AudioAttributes.Builder().setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val track = AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(AudioCapture.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(mode)
            .setBufferSizeInBytes(bufferBytes)
            .build()
        return track to attributes
    }

    return try {
        build(AudioAttributes.USAGE_ASSISTANT)
    } catch (assistantError: UnsupportedOperationException) {
        Timber.w(assistantError, "助手音轨创建失败，尝试媒体音轨：mode=%d bufferBytes=%d", mode, bufferBytes)
        try {
            build(AudioAttributes.USAGE_MEDIA)
        } catch (mediaError: RuntimeException) {
            mediaError.addSuppressed(assistantError)
            SpeechAudioFailureToast.show(context)
            throw mediaError
        }
    } catch (error: RuntimeException) {
        SpeechAudioFailureToast.show(context)
        throw error
    }
}

private object SpeechAudioFailureToast {
    private val main = Handler(Looper.getMainLooper())
    private var nextAllowedAt = 0L

    fun show(context: Context) {
        val app = context.applicationContext
        main.post {
            val now = SystemClock.elapsedRealtime()
            if (now >= nextAllowedAt) {
                Toast.makeText(app, "无法创建音轨，本次语音播报失败", Toast.LENGTH_SHORT).show()
                nextAllowedAt = now + 3_000L
            }
        }
    }
}
