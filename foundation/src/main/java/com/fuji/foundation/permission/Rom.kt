package com.fuji.foundation.permission

import android.os.Build

/** 国产 ROM 识别，用于选择自启动 / 后台弹出页面的检测方式与设置页入口。 */
enum class Rom {
    XIAOMI, HUAWEI, HONOR, OPPO, VIVO, MEIZU, SAMSUNG, ONEPLUS, OTHER;

    companion object {
        val current: Rom by lazy { detect(Build.MANUFACTURER, Build.BRAND) }

        internal fun detect(manufacturer: String?, brand: String?): Rom {
            val m = "${manufacturer.orEmpty()} ${brand.orEmpty()}".lowercase()
            return when {
                m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> XIAOMI
                m.contains("honor") -> HONOR
                m.contains("huawei") -> HUAWEI
                m.contains("oneplus") -> ONEPLUS
                m.contains("oppo") || m.contains("realme") -> OPPO
                m.contains("vivo") || m.contains("iqoo") -> VIVO
                m.contains("meizu") -> MEIZU
                m.contains("samsung") -> SAMSUNG
                else -> OTHER
            }
        }
    }
}
