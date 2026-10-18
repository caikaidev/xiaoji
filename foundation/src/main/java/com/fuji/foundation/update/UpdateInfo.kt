package com.fuji.foundation.update

import com.google.gson.annotations.SerializedName

/**
 * 远端 update.json 结构（与 DuShan 保持兼容）：
 * ```json
 * {
 *   "versionCode": 2,
 *   "versionName": "1.0.1",
 *   "content": "1.修复xx#2.优化xx",
 *   "minSupport": 1,
 *   "url": "https://example.com/app.apk",
 *   "deviceList": ["设备号A", "设备号B", "TEST-*"]
 * }
 * ```
 * - `minSupport`：低于该版本号时强制升级（不可"稍后"）
 * - `deviceList`：灰度白名单，缺省或为空表示全部设备；支持末尾 `*` 前缀匹配
 *
 * Gson 不走 Kotlin 构造函数，字段缺失时会是 null，因此全部声明为可空。
 */
data class UpdateInfo(
    @SerializedName("versionCode") val versionCode: Long? = null,
    @SerializedName("versionName") val versionName: String? = null,
    @SerializedName("content") val content: String? = null,
    @SerializedName("minSupport") val minSupport: Long? = null,
    @SerializedName("url") val url: String? = null,
    @SerializedName("deviceList") val deviceList: List<String>? = null,
) {
    /** `#` 分隔的更新说明转为换行。 */
    val displayContent: String
        get() = content.orEmpty().replace("#", "\n")
}

sealed class UpdateResult {
    data class UpdateAvailable(val info: UpdateInfo, val force: Boolean) : UpdateResult()
    data class NoUpdate(val reason: String) : UpdateResult()
    data class Error(val message: String) : UpdateResult()
}
