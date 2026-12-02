package com.fuji.xiaoji.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * 标准 Camera2 取流方案。
 *
 * 背景：车载 EVS/HDS 那条链路在这台车机上打不开 `/dev/video100`（HDS 传给 EVS 的 streamConfig 宽高为 0），
 * 但系统 Camera2 里有 7 个设备（0~5、100），车机自带预览就是用 Camera2 打开 100 号拿到画面的。
 * 业务预览直接输出到 TextureView；同时保留 ImageReader 取帧路径。
 */
object Camera2Source {
    /** 车机自带预览使用的相机 id；总览画面从这里来。 */
    const val OVERVIEW_ID = "100"
    internal val preferredPreviewSize = Size(1280, 720)

    private const val MIN_FRAME_INTERVAL_MS = 66L

    /** PRIVATE / RGBA_8888 / YUV_420_888 依次降级。 */
    private val FORMAT_CANDIDATES = intArrayOf(
        ImageFormat.PRIVATE,
        PixelFormat.RGBA_8888,
        ImageFormat.YUV_420_888,
    )

    var sink: HikCameraSource.FrameSink? = null
    val callbacks = AtomicLong()
    val delivered = AtomicLong()
    @Volatile var lastError = "-"
        private set
    @Volatile var lastInfo = "-"
        private set
    @Volatile var lastFrameAt = 0L
        private set
    @Volatile var openedId = ""
        private set
    @Volatile var mode = "未启动"
        private set

    private val generation = AtomicLong()
    @Volatile var streaming = false
        private set

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var lastDeliverAt = 0L
    private var requestedFormat = ImageFormat.PRIVATE

    /** 系统里的 Camera2 设备列表。 */
    fun ids(context: Context): List<String> = runCatching {
        manager(context).cameraIdList.toList()
    }.getOrElse { emptyList() }

    /** 选择直显流的尺寸，不随车机窗口的方向或宽高变化。读取特性失败时沿用系统协商。 */
    internal fun directPreviewSize(context: Context): Size? {
        val sizes = runCatching {
            manager(context).getCameraCharacteristics(OVERVIEW_ID)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(SurfaceTexture::class.java)
        }.onFailure { HikLog.w("Camera2 读取直显尺寸失败", it) }.getOrNull().orEmpty()
        val candidates = sizes.filter { it.width > 0 && it.height > 0 }
        if (preferredPreviewSize in candidates) return preferredPreviewSize
        // 优先采用预览级分辨率，再按画幅和像素数接近已验证的 720p 规格选择。
        val previewSizes = candidates.filter { it.width <= 1920 && it.height <= 1080 }
        val aspect = preferredPreviewSize.width.toDouble() / preferredPreviewSize.height
        val area = preferredPreviewSize.width.toLong() * preferredPreviewSize.height
        return previewSizes.ifEmpty { candidates }.minWithOrNull(
            compareBy<Size> { abs(it.width.toDouble() / it.height - aspect) }
                .thenBy { abs(it.width.toLong() * it.height - area) },
        )
    }

    /** 每个设备的朝向、硬件级别和可输出尺寸，用来判断 0~5 是不是单路摄像头。 */
    fun describe(context: Context): String {
        val builder = StringBuilder()
        val list: List<String> = runCatching { manager(context).cameraIdList.toList() }.getOrElse { emptyList() }
        builder.appendLine("Camera2 设备数: ${list.size} -> ${list.joinToString()}")
        for (id in list) {
            val c = runCatching { manager(context).getCameraCharacteristics(id) }.getOrNull()
            if (c == null) {
                builder.appendLine("id=$id 读取特性失败")
                continue
            }
            val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraMetadata.LENS_FACING_FRONT -> "前置"
                CameraMetadata.LENS_FACING_BACK -> "后置"
                CameraMetadata.LENS_FACING_EXTERNAL -> "外接"
                else -> "未知"
            }
            val level = when (c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                else -> "?"
            }
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            builder.appendLine("id=$id $facing $level")
            builder.appendLine("   PRIVATE=[${sizesOf(map, ImageFormat.PRIVATE)}]")
            builder.appendLine("   RGBA=[${sizesOf(map, PixelFormat.RGBA_8888)}]")
            builder.append("   YUV=[${sizesOf(map, ImageFormat.YUV_420_888)}]")
        }
        return builder.toString()
    }

    private fun sizesOf(map: android.hardware.camera2.params.StreamConfigurationMap?, format: Int): String {
        val sizes: Array<Size>? = runCatching { map?.getOutputSizes(format) }.getOrNull()
        if (sizes == null || sizes.isEmpty()) return "-"
        return sizes.joinToString(" ") { "${it.width}x${it.height}" }
    }

    /**
     * 在同一相机线程串行关闭旧会话并启动新会话。迟到的旧回调只能关闭自己的设备。
     */
    fun start(context: Context, id: String, width: Int, height: Int, direct: Surface? = null) {
        start(context, id, width, height, direct, CameraTrace())
    }

    internal fun start(context: Context, id: String, width: Int, height: Int, direct: Surface?, capture: CameraTrace,
                       diagnostics: Boolean = false, onBufferRejected: ((String) -> Unit)? = null) {
        val sizeField = if (diagnostics && direct != null) "referenceSize" else "size"
        capture.log("camera_start", "cameraId=$id $sizeField=${width}x$height direct=${direct != null}")
        ensureThread()
        val token = generation.incrementAndGet()
        streaming = false
        mode = "启动中 id=$id"
        val app = context.applicationContext
        handler!!.post {
            closeInternal(true)
            if (token == generation.get()) {
                resetStats()
                open(app, token, id, width, height, direct, capture, diagnostics, onBufferRejected)
            } else capture.log("camera_cancelled", "generation=$token")
        }
    }

    private fun open(context: Context, token: Long, id: String, width: Int, height: Int, direct: Surface?,
                     capture: CameraTrace, diagnostics: Boolean, onBufferRejected: ((String) -> Unit)?): String {
        val manager = runCatching { manager(context) }.getOrElse {
            fail(capture, "CameraManager 不可用: ${it.message}")
            return lastError
        }
        var list: List<String> = emptyList()
        for (attempt in 0 until 3) {
            val result = runCatching { manager.cameraIdList.toList() }
            if (result.isSuccess) {
                list = result.getOrNull().orEmpty()
                break
            }
            val cause = result.exceptionOrNull()
            if (attempt == 2) {
                return fail(capture, "读取相机列表失败: ${cause?.javaClass?.simpleName} ${cause?.message}")
            }
            runCatching { Thread.sleep(300) }
        }
        if (id !in list) return fail(capture, "设备 $id 不在 Camera2 列表里（当前 ${list.size} 个: ${list.joinToString()}）")
        val h = handler ?: return fail(capture, "相机线程启动失败")
        if (direct != null) {
            runCatching {
                val info = manager.getCameraCharacteristics(id)
                val facing = info.get(CameraCharacteristics.LENS_FACING)
                val activeArray = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                val orientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION)
                val textureSizes = if (diagnostics) {
                    val sizes = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(SurfaceTexture::class.java)?.joinToString(limit = 24)
                    " textureSizes=[$sizes]"
                } else ""
                capture.log("camera_geometry", "cameraId=$id lensFacing=$facing sensorOrientation=$orientation " +
                    "activeArray=${activeArray?.toShortString()}$textureSizes")
            }.onFailure { capture.log("camera_geometry_unavailable", "error=${it.javaClass.simpleName}") }
        }

        // 有可用 Surface 时走直显（零拷贝，最稳）；否则退回 ImageReader 取帧转 Bitmap
        if (direct != null && !direct.isValid) return fail(capture, "预览 Surface 已销毁")
        if (direct == null) {
            var rdr: ImageReader? = null
            for (format in FORMAT_CANDIDATES) {
                rdr = runCatching { ImageReader.newInstance(width, height, format, 3) }.getOrNull()
                if (rdr != null) {
                    requestedFormat = format
                    break
                }
            }
            val target = rdr ?: return fail(capture, "ImageReader 创建失败（$width x $height 三种格式都不支持）")
            reader = target
            target.setOnImageAvailableListener({ r -> onImageAvailable(r) }, h)
        }

        val stateCallback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (generation.get() != token) { camera.close(); return }
                capture.log("device_opened", "cameraId=$id generation=$token")
                device = camera
                openedId = id
                runCatching { openSession(camera, token, id, width, height, direct, capture, diagnostics, onBufferRejected) }
                    .onFailure {
                        fail(capture, "建立会话失败: ${it.message}")
                        runCatching { camera.close() }
                        if (isOutputError(it)) onBufferRejected?.invoke("create_session")
                    }
            }

            override fun onDisconnected(camera: CameraDevice) {
                if (generation.get() != token) { camera.close(); return }
                fail(capture, "相机被其它进程抢占（id=$id）")
                runCatching { camera.close() }
                device = null
            }

            override fun onError(camera: CameraDevice, error: Int) {
                if (generation.get() != token) { camera.close(); return }
                val reason = when (error) {
                    CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "被占用"
                    CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "超出并发上限"
                    CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "系统禁用"
                    CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "设备错误"
                    CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "服务错误"
                    else -> "未知"
                }
                fail(capture, "相机打开失败 id=$id error=$error（$reason）")
                runCatching { camera.close() }
                device = null
            }
        }
        return try {
            capture.log("device_request", "cameraId=$id generation=$token")
            manager.openCamera(id, stateCallback, h)
            mode = "打开请求已发出 id=$id ${if (direct != null) "直显" else "fmt=${formatName(requestedFormat)}"}"
            ""
        } catch (t: Throwable) {
            fail(capture, "openCamera 抛出异常: ${t.javaClass.simpleName} ${t.message}")
        }
    }

    private fun openSession(camera: CameraDevice, token: Long, id: String, width: Int, height: Int, direct: Surface?,
                            capture: CameraTrace, diagnostics: Boolean, onBufferRejected: ((String) -> Unit)?) {
        val targets = ArrayList<Surface>(2)
        val directOk = direct != null && direct.isValid
        if (direct != null && direct.isValid) {
            targets.add(direct)
        } else {
            val surface = reader?.surface
            if (surface == null) {
                fail(capture, "ImageReader surface 为空")
                return
            }
            targets.add(surface)
        }
        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        targets.forEach { request.addTarget(it) }
        request.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        request.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)

        camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (generation.get() != token || device !== camera) { s.close(); return }
                capture.log("session_configured", "cameraId=$id generation=$token")
                session = s
                runCatching {
                    val previewRequest = request.build()
                    if (directOk) logPreviewRequest(previewRequest, capture)
                    val results = if (directOk) previewResults(token, capture, diagnostics) else null
                    if (results != null && !diagnostics) {
                        // 首帧使用同一个预览请求和 Surface。常规连续取流无需逐帧接收元数据。
                        runCatching { s.capture(previewRequest, results, handler) }.onFailure {
                            capture.log("capture_result_unavailable", "sample=first submitError=${it.javaClass.simpleName}")
                        }
                    }
                    s.setRepeatingRequest(previewRequest, if (diagnostics) results else null, handler)
                }
                    .onSuccess {
                        capture.log("stream_started", "cameraId=$id generation=$token")
                        streaming = true
                        val how = if (directOk) "直显" else "fmt=${formatName(requestedFormat)}"
                        mode = "推流中 id=$id ${width}x$height $how"
                    }
                    .onFailure {
                        fail(capture, "setRepeatingRequest 失败: ${it.message}")
                        if (isOutputError(it)) onBufferRejected?.invoke("repeating_request")
                    }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (generation.get() != token || device !== camera) { s.close(); return }
                fail(capture, "会话配置失败 id=$id")
                onBufferRejected?.invoke("configure_failed")
            }
        }, handler)
    }

    // 相机被占用、断连、权限拒绝、Surface 已关闭等错误继续交给原有错误处理。
    private fun isOutputError(error: Throwable): Boolean = error is IllegalArgumentException ||
        (error is CameraAccessException && error.reason == CameraAccessException.CAMERA_ERROR)

    private fun previewResults(token: Long, capture: CameraTrace, diagnostics: Boolean): CameraCaptureSession.CaptureCallback =
        object : CameraCaptureSession.CaptureCallback() {
            private var firstResultAt = -1L
            private var done = false

            override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                if (diagnostics || generation.get() != token || session !== s) return
                capture.log("capture_result_unavailable", "sample=first frame=${failure.frameNumber} reason=${failure.reason}")
            }

            override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                if (done || generation.get() != token || session !== s) return
                val now = SystemClock.elapsedRealtime()
                val label = if (firstResultAt < 0) {
                    firstResultAt = now
                    "first"
                } else {
                    if (now - firstResultAt < 800L) return
                    done = true
                    "later"
                }
                runCatching {
                    val crop = result.get(CaptureResult.SCALER_CROP_REGION)
                    val zoom = if (Build.VERSION.SDK_INT >= 30) result.get(CaptureResult.CONTROL_ZOOM_RATIO) else null
                    val rotate = if (Build.VERSION.SDK_INT >= 31) result.get(CaptureResult.SCALER_ROTATE_AND_CROP) else null
                    capture.log("capture_result", "sample=$label receivedAtMs=$now frame=${result.frameNumber} " +
                        "resultCrop=${crop?.toShortString()} resultZoom=$zoom resultRotateAndCrop=$rotate")
                }.onFailure { capture.log("capture_result_unavailable", "sample=$label error=${it.javaClass.simpleName}") }
            }
        }

    private fun logPreviewRequest(request: CaptureRequest, capture: CameraTrace) {
        runCatching {
            val crop = request.get(CaptureRequest.SCALER_CROP_REGION)
            val zoom = if (Build.VERSION.SDK_INT >= 30) request.get(CaptureRequest.CONTROL_ZOOM_RATIO) else null
            val rotate = if (Build.VERSION.SDK_INT >= 31) request.get(CaptureRequest.SCALER_ROTATE_AND_CROP) else null
            capture.log("capture_request", "template=PREVIEW requestCrop=${crop?.toShortString()} " +
                "requestZoom=$zoom requestRotateAndCrop=$rotate")
        }.onFailure { capture.log("capture_request_unavailable", "error=${it.javaClass.simpleName}") }
    }

    private fun onImageAvailable(r: ImageReader) {
        val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return
        callbacks.incrementAndGet()
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastDeliverAt < MIN_FRAME_INTERVAL_MS || sink == null) return
            lastDeliverAt = now
            val bitmap = when (requestedFormat) {
                ImageFormat.PRIVATE, PixelFormat.RGBA_8888 -> wrapImage(image)
                else -> null
            } ?: return
            lastFrameAt = now
            lastInfo = "${bitmap.width}x${bitmap.height} fmt=${formatName(requestedFormat)}"
            delivered.incrementAndGet()
            sink?.onFrame(bitmap)
        } catch (t: Throwable) {
            fail("处理帧失败: ${t.message}")
        } finally {
            runCatching { image.close() }
        }
    }

    /** Image -> 软件 Bitmap（拷贝一份，避免硬件位图被显示层回收后影响相机缓冲）。 */
    private fun wrapImage(image: Image): Bitmap? {
        return runCatching {
            val hardware = image.hardwareBuffer
            if (hardware == null) {
                fail("Image 没有 hardwareBuffer（fmt=${formatName(requestedFormat)}）")
                return null
            }
            try {
                val wrapped = Bitmap.wrapHardwareBuffer(hardware, null)
                if (wrapped == null) {
                    fail("wrapHardwareBuffer 返回 null")
                    return null
                }
                val copy = wrapped.copy(Bitmap.Config.ARGB_8888, false)
                copy.density = Bitmap.DENSITY_NONE
                copy
            } finally {
                runCatching { hardware.close() }
            }
        }.getOrElse {
            fail("Image 转 Bitmap 失败: ${it.message}")
            null
        }
    }

    /** 关闭会话。close() 会阻塞，所以切到相机线程执行，避免拖住调用方（通常是主线程）。 */
    fun stop(silent: Boolean = false) {
        generation.incrementAndGet()
        streaming = false
        val h = handler
        if (h != null && h.looper != android.os.Looper.myLooper()) {
            h.post { closeInternal(silent) }
        } else {
            closeInternal(silent)
        }
    }

    private fun closeInternal(silent: Boolean) {
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        session = null
        device = null
        reader = null
        openedId = ""
        if (!silent) mode = "已停止"
    }

    fun statsLine(): String =
        if (mode.startsWith("推流中")) "Camera2 $mode"
        else "Camera2 $mode | 回调=${callbacks.get()} 交付=${delivered.get()} 最近=${lastInfo} 错误=${lastError}"

    fun resetStats() {
        callbacks.set(0)
        delivered.set(0)
        lastInfo = "-"
        lastError = "-"
        lastFrameAt = 0L
        lastDeliverAt = 0L
    }

    private fun ensureThread() {
        if (thread != null) return
        val t = HandlerThread("camera2-preview")
        t.start()
        thread = t
        handler = Handler(t.looper)
    }

    private fun manager(context: Context): CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private fun formatName(format: Int): String = when (format) {
        ImageFormat.PRIVATE -> "PRIVATE"
        PixelFormat.RGBA_8888 -> "RGBA_8888"
        ImageFormat.YUV_420_888 -> "YUV_420_888"
        else -> format.toString()
    }

    private fun fail(capture: CameraTrace, reason: String): String {
        capture.log("camera_error", "reason=$reason")
        return fail(reason)
    }

    private fun fail(reason: String): String {
        streaming = false
        lastError = reason
        mode = "失败: $reason"
        HikLog.e("Camera2 $reason")
        return reason
    }
}
