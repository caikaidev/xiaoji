package com.fuji.foundation.update

/**
 * 纯逻辑：根据远端信息、当前版本与设备号判断是否需要更新。
 */
object UpdateDecider {

    fun decide(info: UpdateInfo, currentVersionCode: Long, deviceId: String?): UpdateResult {
        val remote = info.versionCode
            ?: return UpdateResult.Error("update.json 缺少 versionCode")
        if (info.url.isNullOrBlank()) {
            return UpdateResult.Error("update.json 缺少 url")
        }
        if (remote < currentVersionCode) {
            return UpdateResult.NoUpdate("already latest ($currentVersionCode > $remote)")
        }
        if (!isDeviceAllowed(info.deviceList, deviceId)) {
            return UpdateResult.NoUpdate("device '$deviceId' not in whitelist")
        }
        // 同版本覆盖无法提高版本号，因此只能作为可选更新。
        val force = remote > currentVersionCode && info.minSupport != null && currentVersionCode < info.minSupport
        return UpdateResult.UpdateAvailable(info, force)
    }

    /**
     * 白名单为 null 或去空后为空：全部放行；否则设备号需精确匹配，或匹配以 `*` 结尾的前缀规则。
     */
    fun isDeviceAllowed(deviceList: List<String>?, deviceId: String?): Boolean {
        val rules = deviceList.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
        if (rules.isEmpty()) {
            return true
        }
        val id = deviceId?.trim().orEmpty()
        if (id.isEmpty()) {
            return false
        }
        return rules.any { rule ->
            if (rule.endsWith("*")) id.startsWith(rule.dropLast(1)) else id == rule
        }
    }
}
