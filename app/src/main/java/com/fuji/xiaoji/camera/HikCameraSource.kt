package com.fuji.xiaoji.camera

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import com.hikauto.device.server.sdk.CameraListener
import com.hikauto.sdk.hds.HikCameraManager
import java.util.concurrent.atomic.AtomicLong

/**
 * 海康车载终端摄像头取流（HDS 本地服务方案），参考 uniapp 版 hik-video-player 的实测结论：
 *
 * - 画面来自平板本机预装的 `com.hikauto.device.server`，SDK 内部 bindService，不走网络、不走 RTSP；
 * - 只有 Camera01 有数据，输出 2x2 四合一合成帧；Camera02~04 无有效帧，单画面靠裁剪；
 * - 必须给 HDS 一个 Surface（setSurface）它才推流，且只能在 surface 创建时调一次，
 *   重复调用会让 HDS 反复重启 EVS 会话导致黑屏；
 * - 不调 setCameraParams：缺字段会把 HDS 进程搞崩；
 * - 帧回调在 Binder 线程，60fps 全量刷新会卡死 UI，这里节流到约 15fps。
 *
 * SDK 在服务绑定成功前收到的 selectCamera / registerCameraListener / setSurface 会先缓存，
 * 绑定成功（onInitSuccess）后统一下发，所以调用顺序不依赖绑定时机。
 * 服务绑定在进程内只建立一次，离开页面只注销监听和 Surface：重复 init/deInit 会在 SDK 里叠加回调，
 * 绑定成功时重复 setSurface。
 */
object HikCameraSource {
    const val HDS_PACKAGE = "com.hikauto.device.server"
    const val HDS_SERVICE = "com.hikauto.device.server.service.HdsService"
    const val HDS_ACTION = "com.hikauto.sdk.camera.bindCamera"
    /** 只有 Camera01（/dev/video0）有合成帧。 */
    const val CAMERA_ID = "Camera01"
    /** 原有 HDS 取流适配和测试范围为 Android 11+。 */
    const val MIN_SDK = Build.VERSION_CODES.R

    private const val MIN_FRAME_INTERVAL_MS = 66L
    private const val STATS_EVERY_FRAMES = 300L

    /** 接收节流后的帧；回调在 Binder 线程，Bitmap 交给接收方负责回收。 */
    interface FrameSink {
        fun onFrame(bitmap: Bitmap)
    }

    @Volatile
    var sink: FrameSink? = null

    // 统计（任意线程读）
    val callbacks = AtomicLong()
    val delivered = AtomicLong()
    val throttled = AtomicLong()
    val failed = AtomicLong()
    @Volatile var lastFrameAt = 0L
        private set
    @Volatile var lastFrameInfo = "-"
        private set
    @Volatile var lastCameraState: Int? = null
        private set

    @Volatile private var initialized = false
    @Volatile private var listening = false
    @Volatile private var lastDeliverAt = 0L

    private val manager: HikCameraManager get() = HikCameraManager.getInstance()

    @Volatile private var sessionNumber = 0L
    private var listener: CameraListener? = null
    private fun newListener(session: Long) = object : CameraListener.Stub() {
        override fun onBitmapCallback(bitmap: Bitmap?) {
            if (session != sessionNumber) { bitmap?.recycle(); return }
            val n = callbacks.incrementAndGet()
            if (bitmap == null) {
                failed.incrementAndGet()
                HikLog.w("onBitmapCallback: bitmap 为空（第 $n 帧）")
                return
            }
            if (n == 1L) {
                HikLog.i("首帧（onBitmapCallback）: ${bitmap.width}x${bitmap.height} config=${bitmap.config}")
            }
            onFrameArrived("bitmap ${bitmap.width}x${bitmap.height}")
            if (shouldDeliver()) deliver(bitmap) else bitmap.recycle()
        }

        override fun onHardwareBufferCallback(buffer: HardwareBuffer?) {
            if (session != sessionNumber) { buffer?.close(); return }
            val n = callbacks.incrementAndGet()
            if (buffer == null) {
                failed.incrementAndGet()
                HikLog.w("onHardwareBufferCallback: buffer 为空（第 $n 帧）")
                return
            }
            try {
                if (n == 1L) {
                    HikLog.i(
                        "首帧（onHardwareBufferCallback）: ${buffer.width}x${buffer.height} " +
                            "format=${buffer.format} usage=0x${java.lang.Long.toHexString(buffer.usage)} layers=${buffer.layers}"
                    )
                }
                onFrameArrived("buffer ${buffer.width}x${buffer.height} fmt=${buffer.format}")
                if (!shouldDeliver()) return
                // Bitmap 自己持有 buffer 的引用，回调里的 buffer 用完即可关闭
                val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Bitmap.wrapHardwareBuffer(buffer, null) else null
                if (bitmap == null) {
                    failed.incrementAndGet()
                    HikLog.w("wrapHardwareBuffer 返回 null（format=${buffer.format}），第 $n 帧")
                } else {
                    deliver(bitmap)
                }
            } catch (t: Throwable) {
                failed.incrementAndGet()
                HikLog.e("处理 HardwareBuffer 失败（第 $n 帧）", t)
            } finally {
                buffer.close()
            }
        }

        override fun onCameraStateCallback(state: Int) {
            if (session != sessionNumber) return
            lastCameraState = state
            HikLog.i("摄像头状态回调: $state(${stateName(state)})")
        }
    }

    /**
     * 打开取流：首次调用时绑定 HDS 服务，之后每次进入页面重新注册监听并选择 Camera01。
     * 返回 false 表示当前设备不支持。
     */
    fun start(context: Context, cameraId: String = CAMERA_ID): Boolean {
        HikLog.i("start: requested=$cameraId initialized=$initialized listening=$listening")
        if (Build.VERSION.SDK_INT < MIN_SDK) {
            HikLog.e("系统版本 API ${Build.VERSION.SDK_INT} 低于 SDK 要求的 API $MIN_SDK，无法取流")
            return false
        }
        if (!isHdsInstalled(context)) {
            HikLog.e("未找到 $HDS_PACKAGE：当前设备不是海康车载终端，或 <queries> 未生效")
            // 仍然继续尝试绑定，方便从日志里看 SDK 的报错
        }
        sessionNumber++
        resetStats()
        if (!initialize(context)) return false
        val next = newListener(sessionNumber)
        listener = next
        listening = call("registerCameraListener") { manager.registerCameraListener(next) }
        if (!listening) return false
        return call("selectCamera($cameraId)") { manager.selectCamera(cameraId) }
    }

    /** Application 和预览入口共用，失败时允许进入页面后重试。 */
    fun initialize(context: Context): Boolean {
        if (!initialized && Build.VERSION.SDK_INT >= MIN_SDK) {
            initialized = call("init") { manager.init(context.applicationContext) }
        }
        return initialized
    }

    /** 重连：重新下发 selectCamera，不动 Surface（重复 setSurface 会让 HDS 重启会话）。 */
    fun reconnect() {
        HikLog.i("reconnect: ${sdkState()}")
        call("selectCamera($CAMERA_ID)") { manager.selectCamera(CAMERA_ID) }
    }

    fun attachSurface(surface: Surface, width: Int, height: Int): Boolean {
        return call("setSurface(${width}x$height, valid=${surface.isValid})") { manager.setSurface(surface, width, height) }
    }

    fun updateDisplaySize(width: Int, height: Int) {
        call("onUpdateDisplaySize(${width}x$height)") { manager.onUpdateDisplaySize(width, height) }
    }

    fun detachSurface(surface: Surface) {
        call("destroySurface") { manager.destroySurface(surface) }
    }

    /** 离开页面：注销帧监听。服务绑定保留到进程结束。 */
    fun stop() {
        sessionNumber++
        val old = listener
        listener = null
        if (!listening || old == null) return
        call("unregisterCameraListener") { manager.unregisterCameraListener(old) }
        listening = false
        HikLog.i("stop: ${statsLine()}")
    }

    fun isHdsInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(HDS_PACKAGE, 0)
    }.isSuccess

    /** 设备与 HDS 服务信息，进入页面时打印一次，也写进导出的状态文件。 */
    fun environment(context: Context): String = buildString {
        val pm = context.packageManager
        appendLine("设备: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) Android ${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}")
        appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
        appendLine("Build: ${Build.DISPLAY}")
        val info = runCatching { pm.getPackageInfo(HDS_PACKAGE, 0) }.getOrNull()
        if (info == null) {
            appendLine("HDS: 未安装 $HDS_PACKAGE")
        } else {
            @Suppress("DEPRECATION")
            appendLine("HDS: ${info.versionName} (${info.versionCode}) system=${(info.applicationInfo?.flags ?: 0) and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0}")
        }
        val intent = Intent(HDS_ACTION).setClassName(HDS_PACKAGE, HDS_SERVICE)
        val resolved = runCatching { pm.queryIntentServices(intent, PackageManager.MATCH_ALL) }.getOrNull().orEmpty()
        appendLine("HdsService 可解析: ${resolved.isNotEmpty()} ${resolved.joinToString { "${it.serviceInfo.name} exported=${it.serviceInfo.exported} perm=${it.serviceInfo.permission}" }}")
        val hikPackages = runCatching {
            pm.getInstalledPackages(0).map { it.packageName }.filter { it.startsWith("com.hikauto") || it.startsWith("com.hikvision") }
        }.getOrNull().orEmpty()
        append("海康相关应用(${hikPackages.size}): ${hikPackages.sorted().joinToString()}")
    }

    /** 通过反射读 SDK 内部状态（是否绑定成功、会话是否开始），只用于排查。 */
    fun sdkState(): String {
        val m = manager
        fun field(name: String): String = runCatching {
            HikCameraManager::class.java.getDeclaredField(name).apply { isAccessible = true }.get(m)?.toString()
        }.getOrElse { "?" } ?: "null"
        return "bind=${field("mBindSuccess")} session=${field("mSessionStarted")} " +
            "listener=${field("mRegisterListener")} camera=${field("mCamera")} " +
            "service=${if (field("mService") == "null") "null" else "ok"}"
    }

    fun statsLine(): String =
        "回调=${callbacks.get()} 交给视图=${delivered.get()} 节流=${throttled.get()} 失败=${failed.get()} 最近=$lastFrameInfo"

    fun stateName(state: Int?): String = when (state) {
        null -> "无"
        CameraListener.OPEN_CAEMRA_SUCCESS -> "打开成功"
        CameraListener.OPEN_CAMERA_FAILED -> "打开失败"
        CameraListener.CAMERA_PLUGIN -> "摄像头接入"
        CameraListener.CAMERA_PLUGOUT -> "摄像头拔出"
        else -> "未知"
    }

    private fun resetStats() {
        callbacks.set(0)
        delivered.set(0)
        throttled.set(0)
        failed.set(0)
        lastCameraState = null
        lastFrameAt = 0L
        lastDeliverAt = 0L
        lastFrameInfo = "-"
    }

    private fun onFrameArrived(info: String) {
        lastFrameAt = SystemClock.elapsedRealtime()
        lastFrameInfo = info
        val n = callbacks.get()
        if (n % STATS_EVERY_FRAMES == 0L) HikLog.d("帧统计: ${statsLine()}")
    }

    private fun shouldDeliver(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDeliverAt < MIN_FRAME_INTERVAL_MS || sink == null) {
            throttled.incrementAndGet()
            return false
        }
        lastDeliverAt = now
        return true
    }

    private fun deliver(bitmap: Bitmap) {
        val target = sink
        if (target == null) {
            bitmap.recycle()
            return
        }
        delivered.incrementAndGet()
        target.onFrame(bitmap)
    }

    private inline fun call(name: String, block: () -> Unit): Boolean {
        val start = SystemClock.elapsedRealtime()
        return try {
            block()
            HikLog.d("$name 完成 ${SystemClock.elapsedRealtime() - start}ms | ${sdkState()}")
            true
        } catch (t: Throwable) {
            HikLog.e("$name 失败 | ${sdkState()}", t)
            false
        }
    }
}
