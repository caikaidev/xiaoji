package com.fuji.xiaoji.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.ImageView
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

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
    /** Camera2 直显：Surface 可用后回调，由页面把 Surface 交给相机。 */
    var previewSurfaceChanged: (() -> Unit)? = null
    var previewSurface: Surface? = null
        private set

    /** Camera2 直显层：TextureView 支持矩阵变换，可按象限放大画面。 */
    private val textureView = TextureView(context)
    private var textureMode = false
    internal var textureBufferSize: Size? = null
        private set
    internal var diagnosticsEnabled: (() -> Boolean)? = null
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
            applyTextureTransform()
            HikLog.i("切换显示: ${value.label} | 视图 ${width}x$height 帧 ${shown?.let { "${it.width}x${it.height}" } ?: "无"}")
        }

    /** 查询尺寸期间不创建 HDS Surface，也不提前把窗口尺寸交给 Camera2。 */
    internal fun prepareForTexturePreview() {
        textureView.visibility = GONE
        imageView.visibility = GONE
        surfaceView.visibility = GONE
    }

    /** 切换 Camera2 直显 / HDS 位图裁剪两套显示层。 */
    fun enableTexturePreview(enable: Boolean, bufferSize: Size? = null) {
        textureBufferSize = bufferSize
        if (enable) {
            val reference = bufferSize ?: Camera2Source.preferredPreviewSize
            sourceWidth = reference.width
            sourceHeight = reference.height
        }
        textureMode = enable
        textureView.visibility = if (enable) VISIBLE else GONE
        imageView.visibility = if (enable) GONE else VISIBLE
        surfaceView.visibility = if (enable) GONE else VISIBLE
        if (enable) applyTextureTransform()
        HikLog.i("显示层: ${if (enable) "TextureView 直显" else "SurfaceView + 位图裁剪"}")
    }

    /** 销毁被拒绝的固定尺寸缓冲区。重新附着后 TextureView 用窗口尺寸创建全新的 SurfaceTexture。 */
    internal fun retryWithNegotiatedBuffer() {
        if (textureBufferSize == null) return
        val index = indexOfChild(textureView)
        removeView(textureView)
        enableTexturePreview(true)
        addView(textureView, index, textureView.layoutParams)
    }

    private fun applyFixedBuffer(texture: SurfaceTexture): Boolean {
        val size = textureBufferSize ?: return true
        return try {
            texture.setDefaultBufferSize(size.width, size.height)
            true
        } catch (error: RuntimeException) {
            HikLog.w("TextureView 固定缓冲区失败 requested=$size retry=system", error)
            false
        }
    }

    /** 在纹理内选取象限，再将整个视图等比居中显示。 */
    private fun applyTextureTransform() {
        if (!textureMode) return
        val vw = textureView.width
        val vh = textureView.height
        val layout = mode.textureLayout(vw, vh, sourceWidth, sourceHeight) ?: return
        val crop = layout.crop
        textureView.setTransform(Matrix().apply {
            setScale(crop.scaleX, crop.scaleY)
            postTranslate(crop.translateX, crop.translateY)
        })
        // 视图的裁剪边界随显示区域缩放，黑边里不会露出相邻象限。Surface 尺寸不变。
        textureView.scaleX = layout.viewScaleX
        textureView.scaleY = layout.viewScaleY
        val displayWidth = (vw * layout.viewScaleX).roundToInt()
        val displayHeight = (vh * layout.viewScaleY).roundToInt()
        HikLog.i("变换 ${mode.label}: 视图 ${vw}x$vh 参考帧 ${sourceWidth}x$sourceHeight " +
            "显示 ${displayWidth}x$displayHeight renderMode=$mode displayRotation=${display?.rotation} " +
            "textureScale=${crop.scaleX},${crop.scaleY} textureTranslate=${crop.translateX},${crop.translateY} " +
            "viewScale=${layout.viewScaleX},${layout.viewScaleY}")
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
        if (textureMode) {
            val frame = previewBitmap()
            try {
                evidence.captureFrame(frame, mode)
            } finally {
                frame?.recycle()
            }
        } else if (inspectingSurface) {
            evidence.captureSurface(surfaceView, "underlay")
        } else {
            evidence.captureFrame(currentFrame, mode)
        }
    }
    internal fun captureSource(evidence: CameraTestEvidence, id: String) {
        evidence.captureSurface(surfaceView, "$id-surface")
        evidence.captureFrame(currentFrame, mode, "$id-callback")
    }

    /** 只在请求观察的下一次纹理更新时回调一次。 */
    internal var onNextTextureFrame: (() -> Unit)? = null

    internal val textureTimestampNs: Long? get() = textureView.surfaceTexture?.timestamp

    internal fun displayTransform(): String {
        val matrix = FloatArray(9)
        textureView.getTransform(null).getValues(matrix)
        return "content=${matrix.contentToString()} viewScale=${textureView.scaleX},${textureView.scaleY} " +
            "pivot=${textureView.pivotX},${textureView.pivotY}"
    }

    /** 生产端纹理坐标变换，不包含小集选择象限时设置的显示矩阵。 */
    internal fun producerTransform(): String {
        val texture = textureView.surfaceTexture ?: return "unavailable"
        val m = FloatArray(16)
        texture.getTransformMatrix(m)
        return "u=[${m[0]},${m[4]},${m[12]}] v=[${m[1]},${m[5]},${m[13]}]"
    }

    var shownCount = 0L
        private set
    var lastShownAt = 0L
        private set
    @Volatile private var released = false

    fun previewBitmap(): Bitmap? = textureView.getBitmap(
        (textureView.width * textureView.scaleX).roundToInt(),
        (textureView.height * textureView.scaleY).roundToInt(),
    )

    /** 当前显示的帧，供保存截图。 */
    val currentFrame: Bitmap? get() = shown

    init {
        setBackgroundColor(Color.BLACK)
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        textureView.visibility = GONE
        addView(textureView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(imageView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        imageView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyMatrix() }
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (!applyFixedBuffer(st)) enableTexturePreview(true)
                val bufferInfo = if (diagnosticsEnabled?.invoke() == true) " 直显缓冲区=${textureBufferSize ?: "系统协商"}" else ""
                HikLog.i("TextureView 就绪: ${w}x$h$bufferInfo")
                previewSurface = Surface(st)
                previewSurfaceChanged?.invoke()
                applyTextureTransform()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                // TextureView 尺寸变化时会先把默认缓冲区改成视图大小。
                if (!applyFixedBuffer(st)) {
                    // 在布局回调返回后重建，迟到的任务不能替换已销毁或更新的纹理。
                    post {
                        if (!released && isAttachedToWindow && textureView.surfaceTexture === st) retryWithNegotiatedBuffer()
                    }
                }
                applyTextureTransform()
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                val old = previewSurface
                previewSurface = null
                previewSurfaceChanged?.invoke()
                old?.release()
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                shownCount++
                lastShownAt = android.os.SystemClock.elapsedRealtime()
                onNextTextureFrame?.let { callback ->
                    onNextTextureFrame = null
                    callback()
                }
            }
        }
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
            val fittedWidth = (sourceWidth * fit.scaleX).roundToInt().coerceAtLeast(1)
            val fittedHeight = (sourceHeight * fit.scaleY).roundToInt().coerceAtLeast(1)
            surfaceView.layoutParams.width = fittedWidth
            surfaceView.layoutParams.height = fittedHeight
            // 位图层本身裁到同一显示区域，黑边里不会透出相邻象限。
            imageView.layoutParams.width = fittedWidth
            imageView.layoutParams.height = fittedHeight
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        HikLog.i("视图尺寸: ${oldw}x$oldh -> ${w}x$h")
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
