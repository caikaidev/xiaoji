package com.fuji.foundation.update

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import androidx.annotation.RawRes
import timber.log.Timber

/**
 * 发现新版本时以 ALARM 通道循环播放提示音，直到 [stop]（迁移自 DuShan UpdateAlertPlayer）。
 */
class UpdateAlertPlayer(
    private val context: Context,
    @RawRes private val soundRes: Int,
    private val volumePercent: Float = 0.6f,
) {
    private var player: MediaPlayer? = null

    fun start() {
        if (player != null || soundRes == 0) return
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            audioManager.setStreamVolume(
                AudioManager.STREAM_ALARM,
                (max * volumePercent).toInt().coerceAtLeast(1),
                0
            )
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val sessionId = audioManager.generateAudioSessionId()
            player = MediaPlayer.create(context, soundRes, attributes, sessionId)?.apply {
                isLooping = true
                start()
            }
            Timber.i("Update alert started")
        } catch (e: Exception) {
            Timber.e(e, "Failed to start update alert")
        }
    }

    fun stop() {
        player?.let {
            runCatching {
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
        player = null
    }
}
