package com.fuji.foundation.update

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import androidx.annotation.RawRes

/**
 * 检查更新配置。
 *
 * @param defaultUrl 默认的更新检测地址（返回 update.json），可按 debug / release 区分传入
 * @param allowUrlOverride 是否允许在 App 内修改检测地址（见 [UpdateManager.showUrlSettingsDialog]）
 * @param deviceIdProvider 当前设备标识，用于匹配 update.json 中的 `deviceList` 白名单
 * @param alertSoundRes 发现新版本时循环播放的提示音（raw 资源），0 表示不播放
 */
data class UpdateConfig(
    val defaultUrl: String,
    val allowUrlOverride: Boolean = true,
    val deviceIdProvider: (Context) -> String = DeviceIds::androidId,
    @RawRes val alertSoundRes: Int = 0,
)

object DeviceIds {
    @SuppressLint("HardwareIds")
    fun androidId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
}
