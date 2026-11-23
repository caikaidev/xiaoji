package com.fuji.xiaoji.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.ImageView
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 海康摄像头画面：底层 Surface 始终保留在可见区域，收到帧后在上层 ImageView 裁剪。
 * - 现场可暂时隐藏 ImageView，检查同一会话的底层直显是否还在更新。
 * - 显示统一走 ImageView 的 Matrix，切换象限不拷贝位图；
 * - 帧在 Binder 线程到达，所有 View 操作切到主线程；上一帧还没显示时直接丢弃新帧。
 */
class HikCameraView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs), HikCameraSource.FrameSink {

    internal var useUniAppTiming = false
    private val surfaceView = SurfaceView(context)
    private var sourceWidth = 1280
    private var sourceHeight = 720
    internal var firstFrame: ((Bitmap) -> Unit)? = null
    // 收到首帧前保持透明，这样即使帧回调不来，也能看到 HDS 直接渲染到 SurfaceView 上的画面
    private val imageView = ImageView(context).apply { scaleType = ImageView.ScaleType.MATRIX }
    private val displayMatrix = Matrix()
    private val framePending = AtomicBoolean(false)

    var mode: CameraMode = CameraMode.OVERVIEW
        set(value) {
            field = value
            applyMatrix()
            HikLog.i("切换显示: ${value.label} | 视图 ${width}x$height 帧 ${shown?.let { "${it.width}x${it.height}" } ?: "无"}")
        }

    // 以下只在主线程访问。上一帧多保留一轮再回收，避免 RenderThread 还在画它
    private var shown: Bitmap? = null
    private var previous: Bitmap? = null
    var inspectingSurface = false
        private set

    fun inspectSurface(enable: Boolean) {
        inspectingSurface = enable
        imageView.visibility = if (enable) android.view.View.INVISIBLE else android.view.View.VISIBLE
        HikLog.i("同一预览会话切换观察层：${if (enable) "底层 Surface" else "业务裁剪"}")
    }

    internal fun captureObservation(evidence: CameraTestEvidence) {
        if (inspectingSurface) evidence.captureSurface(surfaceView, "underlay")
        else evidence.captureFrame(currentFrame, mode)
    }
    internal fun captureSource(evidence: CameraTestEvidence, id: String) {
        evidence.captureSurface(surfaceView, "$id-surface")
        evidence.captureFrame(currentFrame, mode, "$id-callback")
    }

    var shownCount = 0L
        private set
    var lastShownAt = 0L
        private set
    @Volatile private var released = false

    /** 当前显示的帧，供保存截图。 */
    val currentFrame: Bitmap? get() = shown

    init {
        setBackgroundColor(Color.BLACK)
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        addView(imageView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            private var submitted = false

            override fun surfaceCreated(holder: SurfaceHolder) {
                submitted = false
                val frame = holder.surfaceFrame
                if (useUniAppTiming && holder.surface.isValid) {
                    submitted = HikCameraSource.attachSurface(holder.surface, 1280, 720)
                }
                HikLog.i("surfaceCreated: ${frame.width()}x${frame.height()} 视图 ${width}x$height")
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                HikLog.i("surfaceChanged: ${w}x$h format=$format")
                if (!holder.surface.isValid || w <= 0 || h <= 0) return
                if (!submitted) {
                    submitted = HikCameraSource.attachSurface(holder.surface, w, h)
                } else {
                    HikCameraSource.updateDisplaySize(w, h)
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                HikLog.i("surfaceDestroyed")
                if (submitted) HikCameraSource.detachSurface(holder.surface)
                submitted = false
            }
        })
    }

    /** Binder 线程。 */
    override fun onFrame(bitmap: Bitmap) {
        if (released || !framePending.compareAndSet(false, true)) {
            bitmap.recycle()
            return
        }
        val posted = post {
            framePending.set(false)
            if (released) bitmap.recycle() else swap(bitmap)
        }
        if (!posted) {
            framePending.set(false)
            bitmap.recycle()
        }
    }

    /** 页面销毁时释放帧。 */
    fun release() {
        released = true
        imageView.setImageDrawable(null)
        previous?.recycle()
        shown?.recycle()
        previous = null
        shown = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val fit = CameraMode.OVERVIEW.transform(width, height, sourceWidth, sourceHeight)
        if (fit != null) {
            surfaceView.layoutParams.width = (sourceWidth * fit.scaleX).toInt().coerceAtLeast(1)
            surfaceView.layoutParams.height = (sourceHeight * fit.scaleY).toInt().coerceAtLeast(1)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        HikLog.i("视图尺寸: ${oldw}x$oldh -> ${w}x$h")
        post { applyMatrix() }
    }

    private fun swap(bitmap: Bitmap) {
        previous?.recycle()
        previous = shown
        shown = bitmap
        if (sourceWidth != bitmap.width || sourceHeight != bitmap.height) {
            sourceWidth = bitmap.width
            sourceHeight = bitmap.height
            requestLayout()
        }
        shownCount++
        lastShownAt = android.os.SystemClock.elapsedRealtime()
        applyMatrix()
        // 使用像素坐标作为矩阵输入，忽略回调位图可能附带的设备密度。
        bitmap.density = android.graphics.Bitmap.DENSITY_NONE
        imageView.setImageBitmap(bitmap)
        if (shownCount == 1L) firstFrame?.invoke(bitmap)
        if (shownCount == 1L) {
            imageView.setBackgroundColor(Color.BLACK)
            HikLog.i("已收到画面，在原位 Surface 上方显示业务图像")
        }
    }

    private fun applyMatrix() {
        val frame = shown ?: return
        val t = mode.transform(imageView.width, imageView.height, frame.width, frame.height) ?: return
        displayMatrix.setScale(t.scaleX, t.scaleY)
        displayMatrix.postTranslate(t.translateX, t.translateY)
        imageView.imageMatrix = displayMatrix
        imageView.invalidate()
    }
}
