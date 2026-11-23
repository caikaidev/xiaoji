package com.fuji.xiaoji.camera

import android.content.Context
import android.graphics.Color
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** 把完整 16:9 输出和边框一起放进可见区域，车机横屏时也留出操作空间。 */
internal class CameraTestViewport(context: Context) : FrameLayout(context) {
    private val border = (2 * resources.displayMetrics.density).roundToInt().coerceAtLeast(1)

    init {
        setPadding(border, border, border, border)
        setBackgroundColor(Color.rgb(115, 125, 135))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = (MeasureSpec.getSize(widthMeasureSpec) - 2 * border).coerceAtLeast(1)
        val screenHeight = resources.configuration.screenHeightDp * resources.displayMetrics.density
        val height = (screenHeight * 0.52f - 2 * border).roundToInt().coerceAtLeast(1)
        val scale = requireNotNull(CameraMode.OVERVIEW.transform(width, height, 1280, 720)).scaleX
        super.onMeasure(
            MeasureSpec.makeMeasureSpec((1280 * scale).roundToInt() + 2 * border, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec((720 * scale).roundToInt() + 2 * border, MeasureSpec.EXACTLY),
        )
    }
}

/** 厂家 PDF 的 Surface 生命周期。输出尺寸取自这台车机上曾收到的 1280×720 帧。 */
internal class DirectCameraSurface(
    context: Context,
    private val label: String,
    private val onSubmit: (Boolean) -> Unit,
) : SurfaceView(context), SurfaceHolder.Callback {
    var submitted = false
        private set

    init {
        holder.setFixedSize(1280, 720)
        holder.addCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        HikLog.i("$label surfaceCreated")
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!holder.surface.isValid || width <= 0 || height <= 0) return
        HikLog.i("$label surfaceChanged 输出=${width}x$height 视图=${this.width}x${this.height}")
        submitted = HikCameraSource.attachSurface(holder.surface, width, height)
        onSubmit(submitted)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        HikLog.i("$label surfaceDestroyed")
        HikCameraSource.detachSurface(holder.surface)
        submitted = false
    }
}
