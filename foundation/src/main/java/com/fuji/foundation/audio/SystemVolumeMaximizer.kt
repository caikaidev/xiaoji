package com.fuji.foundation.audio

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import com.fuji.foundation.permission.PlatformPermissions
import timber.log.Timber

/** 需要调整的系统音量流定义（纯常量，不依赖 Android 运行时以便 JVM 单测）。 */
data class SystemVolumeStream(
    val key: String,
    val streamType: Int,
) {
    companion object {
        /** Android API 26+ 全部公开标准音量流。 */
        val STANDARD_STREAMS: List<SystemVolumeStream> = listOf(
            SystemVolumeStream("voice_call", 0),      // AudioManager.STREAM_VOICE_CALL
            SystemVolumeStream("system", 1),          // AudioManager.STREAM_SYSTEM
            SystemVolumeStream("ring", 2),            // AudioManager.STREAM_RING
            SystemVolumeStream("music", 3),           // AudioManager.STREAM_MUSIC
            SystemVolumeStream("alarm", 4),           // AudioManager.STREAM_ALARM
            SystemVolumeStream("notification", 5),    // AudioManager.STREAM_NOTIFICATION
            SystemVolumeStream("dtmf", 8),            // AudioManager.STREAM_DTMF
            SystemVolumeStream("accessibility", 10),  // AudioManager.STREAM_ACCESSIBILITY
        )
    }
}

enum class RingerModeResult {
    ALREADY_NORMAL,
    CHANGED_TO_NORMAL,
    FAILED,
}

enum class StreamMaximizeStatus {
    UPDATED,
    ALREADY_MAX,
    PARTIAL,
    SKIPPED,
    FAILED,
}

data class StreamMaximizeResult(
    val stream: SystemVolumeStream,
    val status: StreamMaximizeStatus,
    val previousVolume: Int? = null,
    val targetMaxVolume: Int? = null,
    val actualVolume: Int? = null,
    val wasMuted: Boolean = false,
    val detail: String? = null,
)

data class SystemVolumeMaximizeReport(
    val volumeFixed: Boolean,
    val ringerModeResult: RingerModeResult?,
    val results: List<StreamMaximizeResult>,
) {
    val updatedCount: Int get() = results.count { it.status == StreamMaximizeStatus.UPDATED }
    val alreadyMaxCount: Int get() = results.count { it.status == StreamMaximizeStatus.ALREADY_MAX }
    val partialCount: Int get() = results.count { it.status == StreamMaximizeStatus.PARTIAL }
    val skippedCount: Int get() = results.count { it.status == StreamMaximizeStatus.SKIPPED }
    val failedCount: Int get() = results.count { it.status == StreamMaximizeStatus.FAILED }
}

/** 系统音频控制端口，供纯逻辑单测替换实现。 */
interface SystemVolumeController {
    val isVolumeFixed: Boolean
    fun ensureNormalRingerMode(): RingerModeResult
    fun getStreamMaxVolume(streamType: Int): Int
    fun getStreamVolume(streamType: Int): Int
    fun isStreamMute(streamType: Int): Boolean
    fun unmuteStream(streamType: Int)
    fun setStreamVolume(streamType: Int, volume: Int)
}

/**
 * 将系统所有音量流静默调至最大。
 *
 * 单个流因权限（如勿扰模式、受保护流）或设备不支持失败时仅记录结果，绝不阻断其余音量流或应用启动。
 */
object SystemVolumeMaximizer {
    private const val TAG = "SystemVolume"

    fun maximize(
        controller: SystemVolumeController,
        streams: List<SystemVolumeStream> = SystemVolumeStream.STANDARD_STREAMS,
    ): SystemVolumeMaximizeReport {
        val fixed = runCatching { controller.isVolumeFixed }.getOrDefault(false)
        if (fixed) {
            return SystemVolumeMaximizeReport(
                volumeFixed = true,
                ringerModeResult = null,
                results = emptyList(),
            )
        }

        val ringerModeResult = runCatching { controller.ensureNormalRingerMode() }
            .getOrElse { RingerModeResult.FAILED }

        val results = streams.distinctBy { it.streamType }.map { stream ->
            maximizeStream(controller, stream)
        }
        return SystemVolumeMaximizeReport(
            volumeFixed = false,
            ringerModeResult = ringerModeResult,
            results = results,
        )
    }

    private fun maximizeStream(
        controller: SystemVolumeController,
        stream: SystemVolumeStream,
    ): StreamMaximizeResult {
        val maxVolume = try {
            controller.getStreamMaxVolume(stream.streamType)
        } catch (error: RuntimeException) {
            return StreamMaximizeResult(
                stream = stream,
                status = StreamMaximizeStatus.FAILED,
                detail = "getMax:${error.javaClass.simpleName}",
            )
        }
        if (maxVolume <= 0) {
            return StreamMaximizeResult(
                stream = stream,
                status = StreamMaximizeStatus.SKIPPED,
                targetMaxVolume = maxVolume,
                detail = "max<=0",
            )
        }

        val previousVolume = try {
            controller.getStreamVolume(stream.streamType)
        } catch (error: RuntimeException) {
            return StreamMaximizeResult(
                stream = stream,
                status = StreamMaximizeStatus.FAILED,
                targetMaxVolume = maxVolume,
                detail = "getCurrent:${error.javaClass.simpleName}",
            )
        }
        val wasMuted = runCatching { controller.isStreamMute(stream.streamType) }.getOrDefault(false)

        if (!wasMuted && previousVolume >= maxVolume) {
            return StreamMaximizeResult(
                stream = stream,
                status = StreamMaximizeStatus.ALREADY_MAX,
                previousVolume = previousVolume,
                targetMaxVolume = maxVolume,
                actualVolume = previousVolume,
                wasMuted = false,
            )
        }

        if (wasMuted) {
            // 部分系统流静音时需先取消静音，单步失败不阻断后续 setStreamVolume。
            runCatching { controller.unmuteStream(stream.streamType) }
        }

        try {
            controller.setStreamVolume(stream.streamType, maxVolume)
        } catch (error: RuntimeException) {
            return StreamMaximizeResult(
                stream = stream,
                status = StreamMaximizeStatus.FAILED,
                previousVolume = previousVolume,
                targetMaxVolume = maxVolume,
                wasMuted = wasMuted,
                detail = "set:${error.javaClass.simpleName}",
            )
        }

        val actualVolume = runCatching { controller.getStreamVolume(stream.streamType) }
            .getOrDefault(maxVolume)
        val stillMuted = runCatching { controller.isStreamMute(stream.streamType) }.getOrDefault(false)
        val status = if (actualVolume >= maxVolume && !stillMuted) {
            StreamMaximizeStatus.UPDATED
        } else {
            StreamMaximizeStatus.PARTIAL
        }
        val detail = when {
            stillMuted -> "still_muted"
            actualVolume < maxVolume -> "readback=$actualVolume/$maxVolume"
            else -> null
        }
        return StreamMaximizeResult(
            stream = stream,
            status = status,
            previousVolume = previousVolume,
            targetMaxVolume = maxVolume,
            actualVolume = actualVolume,
            wasMuted = wasMuted,
            detail = detail,
        )
    }

    /** Android 入口：在车机端启动后将全部系统音量流静默调到最大，并输出诊断日志。 */
    fun maximizeAll(context: Context): SystemVolumeMaximizeReport {
        val app = context.applicationContext ?: context
        val audioManager = app.getSystemService(AudioManager::class.java)
        if (audioManager == null) {
            Timber.tag(TAG).w("系统未提供 AudioManager，跳过启动音量调整")
            return SystemVolumeMaximizeReport(
                volumeFixed = false,
                ringerModeResult = null,
                results = emptyList(),
            )
        }
        val notificationManager = app.getSystemService(NotificationManager::class.java)
        val hasAudioRouting = PlatformPermissions.granted(app, PlatformPermissions.MODIFY_AUDIO_ROUTING)
        val hasPolicyAccess = runCatching { notificationManager?.isNotificationPolicyAccessGranted == true }
            .getOrDefault(false)
        val streams = discoverAndroidStreams()
        val report = maximize(AndroidSystemVolumeController(audioManager, notificationManager), streams)
        Timber.tag(TAG).i(
            "启动音量最大化完成 fixed=%s ringer=%s routingPerm=%s dndAccess=%s updated=%d alreadyMax=%d partial=%d skipped=%d failed=%d",
            report.volumeFixed,
            report.ringerModeResult,
            hasAudioRouting,
            hasPolicyAccess,
            report.updatedCount,
            report.alreadyMaxCount,
            report.partialCount,
            report.skippedCount,
            report.failedCount,
        )
        report.results.forEach { item ->
            Timber.tag(TAG).d(
                "stream=%s(%d) status=%s %s->%s(max=%s) muted=%s detail=%s",
                item.stream.key,
                item.stream.streamType,
                item.status,
                item.previousVolume,
                item.actualVolume,
                item.targetMaxVolume,
                item.wasMuted,
                item.detail ?: "-",
            )
        }
        return report
    }

    /** 全部标准公开流 + 当前系统 ROM 中实际存在的扩展流（蓝牙 SCO、语音助手）。 */
    internal fun discoverAndroidStreams(): List<SystemVolumeStream> = buildList {
        addAll(SystemVolumeStream.STANDARD_STREAMS)
        resolveHiddenStream("bluetooth_sco", "STREAM_BLUETOOTH_SCO")?.let(::add)
        resolveHiddenStream("assistant", "STREAM_ASSISTANT")?.let(::add)
    }

    private fun resolveHiddenStream(key: String, fieldName: String): SystemVolumeStream? = runCatching {
        val value = AudioManager::class.java.getField(fieldName).getInt(null)
        if (value >= 0) SystemVolumeStream(key, value) else null
    }.getOrNull()
}

private class AndroidSystemVolumeController(
    private val audioManager: AudioManager,
    private val notificationManager: NotificationManager?,
) : SystemVolumeController {
    override val isVolumeFixed: Boolean
        get() = audioManager.isVolumeFixed

    override fun ensureNormalRingerMode(): RingerModeResult {
        if (audioManager.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
            return RingerModeResult.ALREADY_NORMAL
        }
        try {
            audioManager.ringerMode = AudioManager.RINGER_MODE_NORMAL
        } catch (_: SecurityException) {
            // 开启勿扰模式时，若具备勿扰策略访问权限则先恢复全部通知，再尝试恢复正常响铃模式。
            val nm = notificationManager
            if (nm != null && runCatching { nm.isNotificationPolicyAccessGranted }.getOrDefault(false)) {
                runCatching {
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                    audioManager.ringerMode = AudioManager.RINGER_MODE_NORMAL
                }
            }
        }
        return if (audioManager.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
            RingerModeResult.CHANGED_TO_NORMAL
        } else {
            RingerModeResult.FAILED
        }
    }

    override fun getStreamMaxVolume(streamType: Int): Int =
        audioManager.getStreamMaxVolume(streamType)

    override fun getStreamVolume(streamType: Int): Int =
        audioManager.getStreamVolume(streamType)

    override fun isStreamMute(streamType: Int): Boolean =
        audioManager.isStreamMute(streamType)

    override fun unmuteStream(streamType: Int) {
        audioManager.adjustStreamVolume(streamType, AudioManager.ADJUST_UNMUTE, 0)
    }

    override fun setStreamVolume(streamType: Int, volume: Int) {
        // flags = 0：静默设置，不弹出系统音量条，不播放调整提示音。
        audioManager.setStreamVolume(streamType, volume, 0)
    }
}
