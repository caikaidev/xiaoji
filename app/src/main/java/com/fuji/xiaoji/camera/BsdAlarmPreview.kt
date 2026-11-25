package com.fuji.xiaoji.camera

internal object BsdAlarmPreview {
    /** 硬件通道号来自合成画面的叠字；ch1～ch4 是预览协议中的象限编号。 */
    fun target(channel: Int, detail: Int, picture: String?, video: String?): String? {
        // 附件生成后的补报可能晚于下一次报警或回正，只让实时上报切换画面。
        if (!picture.isNullOrBlank() || !video.isNullOrBlank()) return null
        return when (channel) {
            5 -> "ch1"
            6 -> "ch2"
            7 -> "ch3"
            3 -> "ch4"
            else -> when (detail) {
                0, 2 -> "left"
                1, 3 -> "right"
                5 -> "front"
                8 -> "behind"
                // 4 为全区域；6、7 的前后方向在文档和 SDK 常量中相反。
                else -> "overview"
            }
        }
    }
}
