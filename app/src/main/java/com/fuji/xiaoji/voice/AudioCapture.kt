package com.fuji.xiaoji.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Build
import java.util.concurrent.Executor
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import timber.log.Timber

/**
 * 16k / 单声道 / 16bit PCM 录音，在独立线程循环读取，每 40ms 回调一块数据。
 * 调用方需确保已获得 RECORD_AUDIO 权限。
 *
 * 音源用 VOICE_RECOGNITION（系统为识别场景做的前处理），并按 [effects] 挂上系统降噪 / 回声消除 / 自动增益。
 * 这些效果由手机厂商实现，部分机型不支持，不支持时只记日志、照常录音。
 */
class AudioCapture(
    private val effects: Effects = Effects(),
    private val onAudio: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
    private val onSilenced: (Boolean) -> Unit = {},
) {
    data class Effects(
        val noiseSuppressor: Boolean = true,
        val echoCanceler: Boolean = true,
        val autoGain: Boolean = false,
    )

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
        // Android 10+ 区分真实麦克风数据和被系统并发录音策略静音的 PCM。
        val recordingCallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                    configs.firstOrNull { it.clientAudioSessionId == record.audioSessionId }
                        ?.let { onSilenced(it.isClientSilenced) }
                }
            }
        } else null
        if (recordingCallback != null) {
            runCatching { record.registerAudioRecordingCallback(Executor { it.run() }, recordingCallback) }
                .onFailure { Timber.w(it, "Audio recording callback registration failed") }
        }
        val attached = attachEffects(record.audioSessionId)
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                running = false
                onError("麦克风启动失败，可能被其他应用占用")
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { record.activeRecordingConfiguration }
                    .onSuccess { config ->
                        config?.let { onSilenced(it.isClientSilenced) }
                        Timber.i("AudioCapture route: device=%s source=%s policySilenced=%s",
                            config?.audioDevice?.type, config?.clientAudioSource,
                            config?.isClientSilenced)
                    }
                    .onFailure { Timber.w(it, "Audio recording configuration query failed") }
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
            if (recordingCallback != null) {
                runCatching { record.unregisterAudioRecordingCallback(recordingCallback) }
            }
            attached.forEach { runCatching { it.release() } }
            runCatching { record.stop() }
            record.release()
            Timber.i("AudioCapture stopped")
        }
    }

    private fun attachEffects(sessionId: Int): List<AudioEffect> {
        val result = mutableListOf<AudioEffect>()
        fun attach(name: String, wanted: Boolean, available: Boolean, create: () -> AudioEffect?) {
            if (!wanted) return
            if (!available) {
                Timber.i("Audio effect %s not available on this device", name)
                return
            }
            runCatching { create()?.apply { enabled = true } }
                .onSuccess { effect ->
                    if (effect != null) result += effect
                    Timber.i("Audio effect %s enabled=%s", name, effect?.enabled)
                }
                .onFailure { Timber.w(it, "Audio effect %s failed", name) }
        }
        attach("NoiseSuppressor", effects.noiseSuppressor, NoiseSuppressor.isAvailable()) {
            NoiseSuppressor.create(sessionId)
        }
        attach("AcousticEchoCanceler", effects.echoCanceler, AcousticEchoCanceler.isAvailable()) {
            AcousticEchoCanceler.create(sessionId)
        }
        attach("AutomaticGainControl", effects.autoGain, AutomaticGainControl.isAvailable()) {
            AutomaticGainControl.create(sessionId)
        }
        return result
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        /** 40ms 数据：16000 * 2 字节 * 0.04 */
        const val CHUNK_BYTES = 1280
    }
}
