package com.fuji.xiaoji.voice.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

/** 蓝紫光球以呼吸和音量变化表达状态，不绘制抢眼的同心圆。 */
class VoiceWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var level: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            if (active) invalidate()
        }

    var active: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var shown = 0f
    private val startTime = System.nanoTime()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val size = minOf(w, h).toFloat()
        if (size <= 0f) return
        orbPaint.shader = RadialGradient(
            w * 0.38f, h * 0.35f, size * 0.62f,
            intArrayOf(Color.rgb(160, 247, 239), Color.rgb(92, 145, 255), Color.rgb(105, 72, 206)),
            floatArrayOf(0f, 0.48f, 1f), Shader.TileMode.CLAMP,
        )
        glowPaint.shader = RadialGradient(
            w / 2f, h / 2f, size / 2f,
            intArrayOf(0x708390FF, 0x008390FF), null, Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val animate = active && ValueAnimator.areAnimatorsEnabled()
        val t = (System.nanoTime() - startTime) / 1_000_000_000f
        shown += ((if (active) level else 0f) - shown) * 0.2f
        val breathe = if (animate) (sin(t * 2 * PI / 2.8) * 0.035).toFloat() else 0f
        val size = minOf(width, height).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        glowPaint.alpha = if (active) 220 else 110
        canvas.drawCircle(cx, cy, size / 2f, glowPaint)
        orbPaint.alpha = if (active) 255 else 200
        canvas.drawCircle(cx, cy, size * (0.31f + breathe + shown * 0.09f), orbPaint)
        // 非活动状态不持续刷新；系统关闭动画时保留静态状态反馈。
        if (animate && isShown) postInvalidateOnAnimation()
    }
}
