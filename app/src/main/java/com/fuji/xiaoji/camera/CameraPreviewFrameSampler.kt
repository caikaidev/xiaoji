package com.fuji.xiaoji.camera

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.Surface
import android.view.Window
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** 对照首帧和后续画面；新建流时另尝试读取首帧前的小集窗口。 */
internal class CameraPreviewFrameSampler(
    private val view: HikCameraView,
    private val window: Window,
    private val surface: Surface,
    private val eventId: String,
    private val eventDetails: String,
    private val automatic: Boolean = false,
    private val isCurrent: () -> Boolean,
) {
    private val app = view.context.applicationContext
    private val armedAt = SystemClock.elapsedRealtime()
    @Volatile private var active = true
    @Volatile private var firstTextureAt = -1L
    private var openingScheduled = false
    private var firstRequested = false
    private var laterRequested = false
    private var steadyRequested = false
    private val first = Runnable { sample("first") }
    private val later = Runnable { sample("later") }
    private val steady = Runnable { sample("steady") }
    private val opening = Runnable {
        openingScheduled = false
        sample("opening")
    }

    fun scheduleOpening() {
        openingScheduled = true
        view.postDelayed(opening, if (automatic) 250 else 100)
    }

    fun isForCurrentPreview(): Boolean = active && isCurrent()

    private fun cancelOpening(reason: String) {
        if (!openingScheduled) return
        openingScheduled = false
        view.removeCallbacks(opening)
        HikLog.i("CameraEvidence event=$eventId sample=opening skipped=$reason")
    }

    fun onFirstTextureUpdate() {
        if (firstTextureAt >= 0L || !isForCurrentPreview()) return
        firstTextureAt = SystemClock.elapsedRealtime()
        cancelOpening("first_texture_arrived")
        // 在本次绘制提交后读取本窗口。两次取样独立排队，首组慢不会挡住后续组。
        view.postOnAnimation(first)
        view.postDelayed(later, 800)
        if (automatic) view.postDelayed(steady, 3_000)
    }

    fun stop(reason: String) {
        if (!active) return
        active = false
        cancelOpening(reason)
        view.removeCallbacks(first)
        view.removeCallbacks(later)
        view.removeCallbacks(steady)
        if (!firstRequested) missing("first", reason)
        if (!laterRequested) missing("later", reason)
        if (automatic && !steadyRequested) missing("steady", reason)
    }

    private fun missing(label: String, reason: String) {
        val text = "$eventDetails armedAtMs=$armedAt missing=$reason atMs=${SystemClock.elapsedRealtime()}"
        HikLog.i("CameraEvidence event=$eventId sample=$label missing=$reason")
        CameraPreviewEvidence.save(app, eventId, label, text, null, null)
    }

    private fun sample(label: String) {
        if (!active) return
        val beforeFirst = label == "opening"
        if (label == "first") firstRequested = true
        if (label == "later") laterRequested = true
        if (label == "steady") steadyRequested = true
        if (!isCurrent() || !surface.isValid) {
            missing(label, "preview_changed")
            return
        }
        val busy = (beforeFirst && openingPending) || (!beforeFirst && pendingPairs >= 2)
        if (busy) {
            missing(label, "copies_busy")
            return
        }

        val buffer = view.textureBufferSize
        val reference = buffer ?: Camera2Source.preferredPreviewSize
        // PixelCopy 会把整个输入缩放到我们提供的位图。位图宽高不能代表车机实际输出。
        val thumbnailBasis = if (buffer == null) "display_reference" else "requested_buffer"
        val pos = IntArray(2)
        view.getLocationInWindow(pos)
        val rect = Rect(pos[0], pos[1], pos[0] + view.width, pos[1] + view.height)
        val decor = window.decorView
        val visibleRect = rect.intersect(0, 0, decor.width, decor.height)
        val textureInfo = if (beforeFirst) "producerTransform=awaiting_first_texture" else
            "textureTimestampNs=${view.textureTimestampNs} producerTransform=${view.producerTransform()}"
        val metadata = "$eventDetails armedAtMs=$armedAt sampleAtMs=${SystemClock.elapsedRealtime()} " +
            "frame=${view.shownCount} lastUpdateMs=${view.lastShownAt} $textureInfo " +
            "requestedBufferSize=${buffer ?: "system"} sourceActualSize=unknown " +
            "sourceReference=${reference.width}x${reference.height} sourceThumbnailBasis=$thumbnailBasis " +
            "view=${view.width}x${view.height} " +
            "windowRect=${rect.toShortString()} windowIncludesOwnOverlays=true " +
            view.displayTransform()

        if (beforeFirst) openingPending = true else pendingPairs++
        val ticket = CameraPreviewEvidence.trackCopy()
        // 纹理尚未更新时只读窗口，不以陈旧缓冲区代表新的相机输入。
        var source: Copy? = if (beforeFirst) Copy(null, "awaiting_first_texture", -1, -1) else null
        var display: Copy? = null
        fun saveWhenReady() {
            val a = source ?: return
            val b = display ?: return
            if (beforeFirst) openingPending = false else pendingPairs--
            val overlap = beforeFirst && b.status == "ok" && firstTextureAt in b.requestedAt..b.completedAt
            val sourceThumbnailSize = a.bitmap?.let { "${it.width}x${it.height}" } ?: "none"
            val result = "$metadata source=${a.status} sourceThumbnailSize=$sourceThumbnailSize " +
                "sourceRequestMs=${a.requestedAt} sourceDoneMs=${a.completedAt} " +
                "display=${b.status} displayRequestMs=${b.requestedAt} displayDoneMs=${b.completedAt} " +
                "firstTextureUpdateMs=$firstTextureAt openingOverlapsFirstTexture=$overlap"
            HikLog.i("CameraEvidence event=$eventId sample=$label $result")
            try {
                CameraPreviewEvidence.save(app, eventId, label, result, a.bitmap, b.bitmap)
            } finally {
                ticket.complete(Unit)
            }
        }

        // 两个 Surface 各自取最新缓冲；请求时间和完成时间分开记录，不能当作逐像素同步帧。
        val edge = if (automatic && label != "steady") 320 else 480
        if (!beforeFirst) copy(reference.width, reference.height, edge, request = { bitmap, listener ->
            PixelCopy.request(surface, bitmap, listener, main)
        }) { source = it; saveWhenReady() }
        copy(if (visibleRect) rect.width() else 0, rect.height(), edge, beforeFirst, { bitmap, listener ->
            PixelCopy.request(window, rect, bitmap, listener, main)
        }) { display = it; saveWhenReady() }
    }

    private data class Copy(val bitmap: Bitmap?, val status: String, val requestedAt: Long, val completedAt: Long)

    private fun copy(
        width: Int, height: Int,
        edge: Int,
        beforeFirst: Boolean = false,
        request: (Bitmap, PixelCopy.OnPixelCopyFinishedListener) -> Unit,
        done: (Copy) -> Unit,
    ) {
        // 较早 Android 版本在 request 调用线程同步回读，因此位图分配和两路请求都在后台。
        readbacks.launch {
            val started = SystemClock.elapsedRealtime()
            fun complete(bitmap: Bitmap?, status: String) {
                val finished = SystemClock.elapsedRealtime()
                main.post {
                    if (bitmap != null && (!active || !isCurrent())) {
                        bitmap.recycle()
                        done(Copy(null, "preview_changed", started, finished))
                    } else done(Copy(bitmap, status, started, finished))
                }
            }
            if (!active || width <= 0 || height <= 0) {
                complete(null, if (active) "empty_bounds" else "preview_changed")
                return@launch
            }
            val scale = minOf(1f, edge.toFloat() / maxOf(width, height))
            val bitmap = try {
                Bitmap.createBitmap((width * scale).roundToInt().coerceAtLeast(1),
                    (height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            } catch (_: OutOfMemoryError) {
                complete(null, "no_memory")
                return@launch
            }
            try {
                if (beforeFirst && firstTextureAt >= 0) {
                    bitmap.recycle()
                    complete(null, "first_texture_arrived_before_request")
                    return@launch
                }
                request(bitmap, PixelCopy.OnPixelCopyFinishedListener { code ->
                    if (code == PixelCopy.SUCCESS) complete(bitmap, "ok")
                    else {
                        bitmap.recycle()
                        complete(null, when (code) {
                            PixelCopy.ERROR_SOURCE_NO_DATA -> "SOURCE_NO_DATA"
                            PixelCopy.ERROR_SOURCE_INVALID -> "SOURCE_INVALID"
                            PixelCopy.ERROR_DESTINATION_INVALID -> "DESTINATION_INVALID"
                            PixelCopy.ERROR_TIMEOUT -> "TIMEOUT"
                            else -> "UNKNOWN_$code"
                        })
                    }
                })
            } catch (error: RuntimeException) {
                bitmap.recycle()
                complete(null, "request_${error.javaClass.simpleName}")
            }
        }
    }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        private val readbacks = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // UI 线程维护并发上限，避免连续切页积压待回读的位图。
        private var pendingPairs = 0
        private var openingPending = false
    }
}
