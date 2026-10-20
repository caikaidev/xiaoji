package com.fuji.xiaoji.voice.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.fuji.xiaoji.R
import kotlin.math.PI
import kotlin.math.sin

/**
 * 语音浮层的动画：中间一个渐变光球，外面三圈光环。
 * 空闲时缓慢呼吸；[level]（0–1，麦克风音量）越大，光球越大、光环扩散越明显；[active] 为 false 时变暗。
 */
class VoiceWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** 目标音量，绘制时平滑过渡。 */
    var level: Float = 0f

    /** 是否在听（回应播报、显示结果时为 false，动画收敛）。 */
    var active: Boolean = true

    private val brand = ContextCompat.getColor(context, R.color.brand)
    private val accent = ContextCompat.getColor(context, R.color.accent)
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = brand
    }
    private var shown = 0f
    private val startTime = System.nanoTime()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        orbPaint.shader = RadialGradient(
            w / 2f, h / 2f, minOf(w, h) / 4f,
            intArrayOf(accent, brand), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
        )
        ringPaint.strokeWidth = minOf(w, h) / 80f
    }

    override fun onDraw(canvas: Canvas) {
        val t = (System.nanoTime() - startTime) / 1_000_000_000f
        val target = if (active) level else 0f
        shown += (target - shown) * 0.25f
        val cx = width / 2f
        val cy = height / 2f
        val base = minOf(width, height) / 5f
        val breathe = (sin(t * 2 * PI / 2.4) * 0.05).toFloat()
        val orb = base * (1f + breathe + shown * 0.35f)
        for (i in 0 until 3) {
            // 三圈光环依次向外扩散并淡出
            val phase = ((t * (0.6f + shown)) + i / 3f) % 1f
            ringPaint.alpha = ((1f - phase) * (if (active) 140 else 60)).toInt()
            canvas.drawCircle(cx, cy, orb * (1f + phase * (0.6f + shown)), ringPaint)
        }
        orbPaint.alpha = if (active) 255 else 170
        canvas.drawCircle(cx, cy, orb, orbPaint)
        postInvalidateOnAnimation()
    }
}
