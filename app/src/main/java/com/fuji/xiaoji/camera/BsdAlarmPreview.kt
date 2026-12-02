package com.fuji.xiaoji.camera

internal object BsdAlarmPreview {
    data class Decision(val target: String?, val reason: String)

    /** 硬件通道号来自合成画面的叠字；ch1～ch4 是预览协议中的象限编号。 */
    fun decide(channel: Int, detail: Int, picture: String?, video: String?): Decision {
        // 附件生成后的补报可能晚于下一次报警或回正，只让实时上报切换画面。
        if (!picture.isNullOrBlank() || !video.isNullOrBlank()) return Decision(null, "attachment_followup")
        val channelTarget = when (channel) {
            5 -> "ch1"
            6 -> "ch2"
            7 -> "ch3"
            3 -> "ch4"
            else -> null
        }
        if (channelTarget != null) return Decision(channelTarget, "channel_mapping")
        return when (detail) {
            0, 2 -> Decision("left", "detail_direction")
            1, 3 -> Decision("right", "detail_direction")
            5 -> Decision("front", "detail_direction")
            8 -> Decision("behind", "detail_direction")
            4 -> Decision("overview", "all_regions")
            // 未确认 255 的协议含义。无法识别通道时，避免覆盖已有单路预览。
            255 -> Decision(null, "unmapped_detail_255")
            // 6、7 的前后方向在文档和 SDK 常量中相反。
            6, 7 -> Decision("overview", "ambiguous_direction")
            else -> Decision("overview", "unmapped_alarm")
        }
    }
}
