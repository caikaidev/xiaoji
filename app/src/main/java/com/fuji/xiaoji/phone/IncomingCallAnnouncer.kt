package com.fuji.xiaoji.phone

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.fuji.xiaoji.voice.AudioCapture
import com.fuji.xiaoji.voice.VoiceConfig
import com.fuji.xiaoji.voice.XfTtsClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import timber.log.Timber

/** 来电短提示：与监听并行，命中接听口令或结束来电时即可取消。 */
internal class IncomingCallAnnouncer {
    private val config = VoiceConfig.fromBuild()
    private val synth = XfTtsClient(OkHttpClient(), config)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    @Volatile private var track: AudioTrack? = null

    fun play(label: String, onPlaybackStarted: () -> Unit, onFinished: (Boolean) -> Unit) {
        playText(PhoneAnswerCommand.announcement(label), onPlaybackStarted, onFinished)
    }

    fun playText(text: String, onPlaybackStarted: () -> Unit, onFinished: (Boolean) -> Unit) {
        stop()
        val content = text.trim()
        if (content.isBlank()) {
            onFinished(false)
            return
        }
        job = scope.launch {
            var success = false
            try {
                withTimeout(6_000L) {
                    check(config.isConfigured) { "语音合成未配置" }
                    val pcm = withContext(Dispatchers.IO) { synth.synthesize(content) }
                    check(pcm.isNotEmpty()) { "空语音数据" }
                    playPcm(pcm, onPlaybackStarted)
                    success = true
                }
            } catch (cancel: CancellationException) {
                if (!currentCoroutineContext().isActive) throw cancel
                Timber.w("Incoming call TTS timeout")
            } catch (error: Exception) {
                Timber.w("Incoming call TTS unavailable: %s", error.javaClass.simpleName)
            } finally {
                if (currentCoroutineContext().isActive) onFinished(success)
            }
        }
    }

    private suspend fun playPcm(pcm: ByteArray, onPlaybackStarted: () -> Unit) {
        val speaker = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(AudioCapture.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size).build()
        track = speaker
        try {
            check(speaker.state != AudioTrack.STATE_UNINITIALIZED)
            check(speaker.write(pcm, 0, pcm.size) == pcm.size)
            speaker.play()
            onPlaybackStarted()
            while (speaker.playbackHeadPosition < pcm.size / 2) delay(20)
        } finally {
            track = null
            runCatching { speaker.stop() }
            runCatching { speaker.release() }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        track?.let { runCatching { it.pause() } }
    }

    fun close() {
        stop()
        scope.cancel()
    }
}
