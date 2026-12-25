package com.fuji.xiaoji.voice

/** 固定唤醒档位；持久化和引擎都只接受以下三个值。 */
enum class WakeSensitivity(val threshold: Int, val label: String) {
    SENSITIVE(900, "灵敏"),
    BALANCED(960, "均衡"),
    STRICT(1050, "严格");

    companion object {
        fun fromThreshold(value: Int): WakeSensitivity =
            entries.firstOrNull { it.threshold == value } ?: BALANCED
    }
}
