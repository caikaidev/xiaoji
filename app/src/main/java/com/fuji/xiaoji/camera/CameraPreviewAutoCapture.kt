package com.fuji.xiaoji.camera

/** 只在主线程的业务指令、Surface 就绪或切换时调用。没有可用 Surface 时不占采样额度。 */
internal class CameraPreviewAutoCapture {
    private companion object {
        const val REPEAT_INTERVAL_MS = 20_000L
        const val BURST_WINDOW_MS = 4_000L
        const val MAX_BURST = 4
    }

    data class Picture(val page: Long, val signal: String, val mode: CameraMode, val renderMode: CameraMode)
    data class Request(val picture: Picture, val traceId: String, val triggerElapsedMs: Long)

    var current: Request? = null
        private set
    private var lastPicture: Picture? = null
    private var lastStream: String? = null
    private var lastStart = 0L
    private val recent = ArrayDeque<Long>()

    fun requested(page: Long, signal: String?, mode: CameraMode, renderMode: CameraMode, traceId: String, at: Long) {
        current = signal?.let { Request(Picture(page, it, mode, renderMode), traceId, at) }
    }

    fun clear(page: Long) {
        if (current?.picture?.page == page) current = null
    }

    fun acquire(request: Request, stream: String, now: Long, onBurst: (Long) -> Unit = {}): Boolean {
        if (current?.picture != request.picture) return false
        if (request.picture == lastPicture && stream == lastStream && now - lastStart < REPEAT_INTERVAL_MS) return false
        while (recent.isNotEmpty() && now - recent.first() >= BURST_WINDOW_MS) recent.removeFirst()
        if (recent.size >= MAX_BURST) {
            onBurst(recent.first() + BURST_WINDOW_MS - now)
            return false
        }
        recent.addLast(now)
        lastStart = now
        lastStream = stream
        lastPicture = request.picture
        return true
    }
}
