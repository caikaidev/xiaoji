package com.fuji.xiaoji.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import timber.log.Timber

/**
 * 普通第三方 App 的通信路由能力 POC。
 *
 * 不声明 MODE_IN_CALL、也不将自己设置为默认拨号器。
 * setCommunicationDevice() 返回 true 仅代表平台接受请求，不能证明真实蜂窝通话已切换。
 * 需要结合原生电话界面状态和听感判断，结束时 clearCommunicationDevice()。
 */
class CellularSpeakerRouteProbe(
    private val context: Context,
    private val onUpdate: (String) -> Unit,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0
    private var requested = false

    fun requestSpeaker(): String {
        if (telephony?.callState != TelephonyManager.CALL_STATE_OFFHOOK)
            return publish("当前不是 OFFHOOK，不能请求通话免提")
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.MODIFY_AUDIO_SETTINGS)
            != PackageManager.PERMISSION_GRANTED)
            return publish("缺少 MODIFY_AUDIO_SETTINGS（普通安装权限）")
        val audio = audioManager ?: return publish("AudioManager 不可用")
        val token = ++generation
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val available = audio.availableCommunicationDevices
            val speaker = available.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && it.isSink }
                ?: return publish("通信输出列表里没有内置扬声器，不能切换；类型：${available.joinToString { it.type.toString() }}")
            val accepted = runCatching { audio.setCommunicationDevice(speaker) }.getOrElse {
                Timber.w(it, "Speaker route request threw exception")
                return publish("免提 API 抛异常：${it.javaClass.simpleName}")
            }
            requested = accepted
            val initial = "setCommunicationDevice=$accepted；当前通信设备：${describe(audio.communicationDevice)}；audioMode=${audio.mode}"
            publish(initial + "\nAPI 返回不是蜂窝通话路由成功证明")
            if (accepted) {
                listOf(350L, 1_500L).forEach { delay ->
                    main.postDelayed({
                        if (token == generation && requested &&
                            telephony?.callState == TelephonyManager.CALL_STATE_OFFHOOK) {
                            publish("请求后${delay}ms：通信设备=${describe(audio.communicationDevice)}；audioMode=${audio.mode}\n请核对系统通话免提按钮和实际声音")
                        }
                    }, delay)
                }
            }
            initial
        } else {
            @Suppress("DEPRECATION")
            runCatching { audio.isSpeakerphoneOn = true }
                .fold(
                    onSuccess = {
                        requested = true
                        @Suppress("DEPRECATION")
                        publish("旧版 setSpeakerphoneOn 已执行，系统报告=${audio.isSpeakerphoneOn}；需验证真实通话声音")
                    },
                    onFailure = { publish("旧版免提路由异常：${it.javaClass.simpleName}") }
                )
        }
    }

    fun restoreDefault(): String {
        generation++
        val audio = audioManager ?: return publish("AudioManager 不可用")
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audio.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn = false
            }
            requested = false
            publish("已撤销小集的通信路由请求；由系统拨号器选择设备")
        }.getOrElse {
            publish("撤销路由请求失败：${it.javaClass.simpleName}")
        }
    }

    /** 每次通话结束、服务停止或销毁都必须撤销以免影响下一轮音频。 */
    fun onCallEnded() {
        if (requested) restoreDefault()
        else generation++
    }

    private fun publish(text: String): String {
        CellularCallDiagnostics.speaker = text
        // 挂断时恢复路由属于清理动作，不应覆盖刚刚的免提测试证据。
        if (!text.startsWith("已撤销小集") && !text.startsWith("撤销路由请求")) {
            CellularCallDiagnostics.lastSpeakerTest = text
        }
        // 专用白名单日志标签。只包含 API 返回、设备类型、音频模式及阶段，不包含通讯录和语音文本。
        Timber.tag("CellularSpeakerDiag").i("event=route result=%s", text.replace('\n', ' '))
        onUpdate(text)
        return text
    }

    private fun describe(info: AudioDeviceInfo?): String = info?.let {
        when (it.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "内置扬声器"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "听筒"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙通话"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机"
            else -> "type=${it.type}"
        }
    } ?: "系统未指定"
}
