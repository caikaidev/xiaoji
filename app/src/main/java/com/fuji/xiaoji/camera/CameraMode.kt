package com.fuji.xiaoji.camera

/**
 * 显示模式。
 *
 * 海康 HDS 服务只输出一路 2x2 四合一合成帧（Camera01），没有服务端切换单画面的接口：
 * 总览显示整帧，视频1~4 放大合成帧的对应象限（左上 / 右上 / 左下 / 右下）。
 */
enum class CameraMode(val label: String, private val column: Int, private val row: Int) {
    OVERVIEW("总览", 0, 0),
    CH1("视频1", 0, 0),
    CH2("视频2", 1, 0),
    CH3("视频3", 0, 1),
    CH4("视频4", 1, 1);

    /**
     * 把 [frameWidth] x [frameHeight] 的合成帧铺满 [viewWidth] x [viewHeight] 视图所需的缩放与平移
     * （ImageView 的 Matrix）。与 uniapp 版一致，拉伸铺满、不留黑边。尺寸无效时返回 null。
     */
    fun transform(viewWidth: Int, viewHeight: Int, frameWidth: Int, frameHeight: Int): Transform? {
        if (viewWidth <= 0 || viewHeight <= 0 || frameWidth <= 0 || frameHeight <= 0) return null
        if (this == OVERVIEW) {
            return Transform(viewWidth.toFloat() / frameWidth, viewHeight.toFloat() / frameHeight, 0f, 0f)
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
