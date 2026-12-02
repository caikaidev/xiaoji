package com.fuji.xiaoji.camera

/**
 * 显示模式。
 *
 * 车机把 4 路摄像头合成成一张 2x2 画面（camera id 100），OSD 实测布局：
 * 左上 前视(CH5)、右上 后视(CH6)、左下 左视(CH7)、右下 CH3。
 * 总览显示整帧，其余模式放大对应象限；按钮文案直接用通道名。
 *
 * 注意：0~5 号 Camera2 设备里，未接入的通道会让 v4l2 STREAMON 死循环并拖垮 cameraserver，
 * 只能用 100 号合成画面，单路只能靠裁剪（硬件上拿不到独立的单路流）。
 */
enum class CameraMode(val label: String, val column: Int, val row: Int) {
    OVERVIEW("总览", 0, 0),
    CH1("前视（CH5）", 0, 0),
    CH2("后视（CH6）", 1, 0),
    CH3("左视（CH7）", 0, 1),
    CH4("CH3", 1, 1);

    companion object {
        // ch1~ch4 是原协议象限编号，和画面叠字中的硬件通道号独立。
        fun fromWire(value: String): CameraMode? = when (value) {
            "all", "overview" -> OVERVIEW
            "ch1" -> CH1
            "ch2" -> CH2
            "ch3" -> CH3
            "ch4" -> CH4
            else -> null
        }
    }

    /**
     * 把 [frameWidth] x [frameHeight] 的合成帧映射到 [viewWidth] x [viewHeight] 视图所需的缩放与平移
     * （ImageView 的 Matrix）。总览等比居中，其余模式沿用象限变换。
     */
    fun transform(viewWidth: Int, viewHeight: Int, frameWidth: Int, frameHeight: Int): Transform? {
        if (viewWidth <= 0 || viewHeight <= 0 || frameWidth <= 0 || frameHeight <= 0) return null
        if (this == OVERVIEW) {
            val scale = minOf(viewWidth.toFloat() / frameWidth, viewHeight.toFloat() / frameHeight)
            return Transform(scale, scale, (viewWidth - frameWidth * scale) / 2f,
                (viewHeight - frameHeight * scale) / 2f)
        }
        // 象限宽高是整帧的一半，所以缩放加倍，再把目标象限平移到原点
        return Transform(
            scaleX = viewWidth * 2f / frameWidth,
            scaleY = viewHeight * 2f / frameHeight,
            translateX = -column * viewWidth.toFloat(),
            translateY = -row * viewHeight.toFloat(),
        )
    }

    internal fun textureLayout(viewWidth: Int, viewHeight: Int, frameWidth: Int, frameHeight: Int): TextureLayout? {
        val fit = OVERVIEW.transform(viewWidth, viewHeight, frameWidth, frameHeight) ?: return null
        // TextureView 已将合成帧映射到视图坐标，再在这些坐标中选择象限。
        val crop = requireNotNull(transform(viewWidth, viewHeight, viewWidth, viewHeight))
        return TextureLayout(
            crop = crop,
            viewScaleX = frameWidth * fit.scaleX / viewWidth,
            viewScaleY = frameHeight * fit.scaleY / viewHeight,
        )
    }

    data class Transform(val scaleX: Float, val scaleY: Float, val translateX: Float, val translateY: Float)

    internal data class TextureLayout(val crop: Transform, val viewScaleX: Float, val viewScaleY: Float)
}
