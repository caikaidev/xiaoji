package com.fuji.xiaoji.camera

/**
 * 显示模式。
 *
 * 业务可按配置展示合成帧的象限，逐路诊断始终显示完整源：
 * 总览显示整帧，视频1~4 放大合成帧的对应象限（左上 / 右上 / 左下 / 右下）。
 */
enum class CameraMode(val label: String, private val column: Int, private val row: Int) {
    OVERVIEW("总览", 0, 0),
    CH1("视频1", 0, 0),
    CH2("视频2", 1, 0),
    CH3("视频3", 0, 1),
    CH4("视频4", 1, 1);

    /**
     * 把 [frameWidth] x [frameHeight] 的合成帧映射到 [viewWidth] x [viewHeight] 视图所需的缩放与平移
     * （ImageView 的 Matrix）。总览等比居中，其余模式沿用已标定的象限变换。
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

    data class Transform(val scaleX: Float, val scaleY: Float, val translateX: Float, val translateY: Float)
}
