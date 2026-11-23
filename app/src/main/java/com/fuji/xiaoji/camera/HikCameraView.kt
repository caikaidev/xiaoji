package com.fuji.xiaoji.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.ImageView
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 海康摄像头画面：屏外 SurfaceView（只用来让 HDS 推流）+ ImageView（显示帧回调并按象限裁剪）。
 *
 * - SurfaceView 不能 GONE：surface 销毁后 HDS 推流中断、帧回调停止；
 *   直接显示又会被按 2:1 居中留黑边，所以收到帧后把它移出屏幕（setX 负值），surface 保持有效；
 * - 显示统一走 ImageView 的 Matrix，切换象限不拷贝位图；
 * - 帧在 Binder 线程到达，所有 View 操作切到主线程；上一帧还没显示时直接丢弃新帧。
 */
class HikCameraView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs), HikCameraSource.FrameSink {

    private val surfaceView = SurfaceView(context)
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
    private var surfaceMovedOut = false
    var shownCount = 0L
        private set
    var lastShownAt = 0L
        private set
    @Volatile private var released = false

    /** 当前显示的帧，供保存截图。 */
    val currentFrame: Bitmap? get() = shown

    init {
        setBackgroundColor(Color.BLACK)
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(imageView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val frame = holder.surfaceFrame
                HikLog.i("surfaceCreated: ${frame.width()}x${frame.height()} 视图 ${width}x$height")
                // 只在这里 setSurface 一次，切换模式不再重复调用
                HikCameraSource.attachSurface(holder.surface, frame.width(), frame.height())
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                HikLog.i("surfaceChanged: ${w}x$h format=$format")
                HikCameraSource.updateDisplaySize(w, h)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                HikLog.i("surfaceDestroyed")
                HikCameraSource.detachSurface(holder.surface)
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

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        HikLog.i("视图尺寸: ${oldw}x$oldh -> ${w}x$h")
        post { applyMatrix() }
    }

    private fun swap(bitmap: Bitmap) {
        previous?.recycle()
        previous = shown
        shown = bitmap
        shownCount++
        lastShownAt = android.os.SystemClock.elapsedRealtime()
        applyMatrix()
        imageView.setImageBitmap(bitmap)
        if (!surfaceMovedOut && shownCount >= 2) {
            surfaceMovedOut = true
            surfaceView.x = -5000f
            imageView.setBackgroundColor(Color.BLACK)
            HikLog.i("已收到画面，SurfaceView 移出屏幕，改由 ImageView 显示")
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
