package com.fuji.xiaoji.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import timber.log.Timber

/** 部分车机暂时无法分配助手音轨，仅在创建失败时尝试媒体音轨。 */
internal fun createSpeechAudioTrack(mode: Int, bufferBytes: Int): Pair<AudioTrack, AudioAttributes> {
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
        } catch (mediaError: UnsupportedOperationException) {
            mediaError.addSuppressed(assistantError)
            throw mediaError
        }
    }
}
