package com.fuji.xiaoji.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import timber.log.Timber

/**
 * 16k / 单声道 / 16bit PCM 录音，在独立线程循环读取，每 40ms 回调一块数据。
 * 调用方需确保已获得 RECORD_AUDIO 权限。
 */
class AudioCapture(
    private val onAudio: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile private var running = false
    private var thread: Thread? = null

    val isRunning: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        if (minBuffer <= 0) {
            onError("录音参数不支持（$minBuffer）")
            return
        }
        val record = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, CHANNEL, ENCODING,
                maxOf(minBuffer, CHUNK_BYTES * 4))
        } catch (t: Throwable) {
            Timber.e(t, "AudioRecord create failed")
            onError("无法打开麦克风：${t.message}")
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            onError("无法打开麦克风，可能被其他应用占用")
            return
        }
        running = true
        thread = Thread({ loop(record) }, "xiaoji-audio").apply { start() }
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    private fun loop(record: AudioRecord) {
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                running = false
                onError("麦克风启动失败，可能被其他应用占用")
                return
            }
            Timber.i("AudioCapture started")
            val buffer = ByteArray(CHUNK_BYTES)
            while (running) {
                val read = record.read(buffer, 0, buffer.size)
                if (read > 0) {
                    onAudio(buffer.copyOf(read))
                } else if (read < 0) {
                    running = false
                    onError("录音读取失败（$read）")
                }
            }
        } catch (t: Throwable) {
            Timber.e(t, "AudioCapture loop failed")
            running = false
            onError("录音异常：${t.message}")
        } finally {
            runCatching { record.stop() }
            record.release()
            Timber.i("AudioCapture stopped")
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        /** 40ms 数据：16000 * 2 字节 * 0.04 */
        const val CHUNK_BYTES = 1280
    }
}
