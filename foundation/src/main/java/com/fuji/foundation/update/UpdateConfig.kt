package com.fuji.foundation.update

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import androidx.annotation.RawRes

/**
 * 检查更新配置。
 *
 * 检测地址的优先级：App 内手动修改的地址（[allowUrlOverride] 为 true 时）> [urlProvider] > [defaultUrl]。
 * 地址由宿主注入，foundation 本身不内置任何地址。
 *
 * @param defaultUrl 默认的更新检测地址（返回 update.json），一般由宿主通过 BuildConfig 注入
 * @param urlProvider 运行时动态计算地址（如按渠道、环境、登录租户切换），返回空串则退回 [defaultUrl]
 * @param allowUrlOverride 是否允许在 App 内修改检测地址（见 [UpdateManager.showUrlSettingsDialog] / [UpdateManager.setUpdateUrl]）
 * @param deviceIdProvider 当前设备标识，用于匹配 update.json 中的 `deviceList` 白名单
 * @param alertSoundRes 发现新版本时循环播放的提示音（raw 资源），0 表示不播放
 * @param infoProvider 宿主自定义获取协议，在 IO 线程执行；参数为生效地址，返回 null 表示暂无升级。
 * 未配置时沿用 GET 静态 JSON。
 * @param onUpdateAvailable 每次检测确认有升级时调用，用于通知宿主。
 */
data class UpdateConfig(
    val defaultUrl: String = "",
    val urlProvider: ((Context) -> String)? = null,
    val allowUrlOverride: Boolean = true,
    val deviceIdProvider: (Context) -> String = DeviceIds::androidId,
    @RawRes val alertSoundRes: Int = 0,
    val infoProvider: (suspend (String) -> UpdateInfo?)? = null,
    val onUpdateAvailable: ((UpdateResult.UpdateAvailable) -> Unit)? = null,
    // 由宿主显式启用；启用后不降级到系统交互安装。
    val silentInstall: Boolean = false,
    // 仅用于受管理的终端：检测到更高版本便自动下载、静默安装，不走交互流程。
    val automaticInstall: Boolean = false,
)

object DeviceIds {
    @SuppressLint("HardwareIds")
    fun androidId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
}
