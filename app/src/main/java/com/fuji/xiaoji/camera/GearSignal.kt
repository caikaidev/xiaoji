package com.fuji.xiaoji.camera

/** 主机的档位码表示物理方向，画面象限由车上的标定决定。 */
internal enum class GearSignal(val position: String?) {
    CLOSE(null), REVERSE("behind"), LEFT("left"), RIGHT("right");

    companion object {
        fun fromCode(code: Int?): GearSignal? = when (code) {
            in 0..15 -> CLOSE
            16 -> REVERSE
            17 -> LEFT
            18 -> RIGHT
            else -> null
        }
    }
}
