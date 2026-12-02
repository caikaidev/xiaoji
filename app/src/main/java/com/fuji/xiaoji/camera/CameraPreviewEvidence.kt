package com.fuji.xiaoji.camera

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt

/** 业务预览快照缓存在本机，供摄像头现场测试页导出和分享。 */
internal object CameraPreviewEvidence {
    private const val MAX_EVENTS = 96
    private const val SAMPLES_PER_EVENT = 4
    private const val MAX_IMAGE_BYTES = 96 * 1024
    private const val MAX_METADATA_BYTES = 4 * 1024
    private const val IMAGE_EDGE = 640
    internal val maxAgeMs = TimeUnit.DAYS.toMillis(1)
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "camera-preview-evidence").apply { isDaemon = true }
    }
    private val slots = Semaphore(4)
    private val unsafe = Regex("[^A-Za-z0-9_-]")

    // 所有引用计数都在写线程访问，分享过程中仍可继续收图。
    private val exportPins = mutableMapOf<File, Int>()
    private val pendingCopies = mutableSetOf<CompletableDeferred<Unit>>()
    private val indexFields = Regex("""\b(?:capture|signal|triggerId|mode|renderMode)=\S+""")

    fun cleanupOnStartup(context: Context) {
        val app = context.applicationContext
        worker.execute {
            runCatching { prune(File(app.cacheDir, "camera-preview-evidence"), checkSamples = true) }
                .onFailure { HikLog.w("业务预览缓存清理失败", it) }
        }
    }

    /** 只等待分享前已经提交给 PixelCopy 的请求，新回调可以照常采集。 */
    fun trackCopy(): CompletableDeferred<Unit> {
        val ticket = CompletableDeferred<Unit>()
        synchronized(pendingCopies) { pendingCopies.add(ticket) }
        ticket.invokeOnCompletion { synchronized(pendingCopies) { pendingCopies.remove(ticket) } }
        return ticket
    }

    suspend fun awaitCopiesForExport() {
        val pending = synchronized(pendingCopies) { pendingCopies.toList() }
        if (pending.isNotEmpty() && withTimeoutOrNull(1_500L) { pending.forEach { it.await() }; true } == null) {
            HikLog.w("CameraEvidence export_wait_timeout pending=${pending.count { !it.isCompleted }}")
        }
    }

    /** 接管两个独立的诊断位图，包含排队饱和、部分取帧失败及退出页面的情况。 */
    fun save(context: Context, eventId: String, sample: String, metadata: String, source: Bitmap?, display: Bitmap?) {
        val app = context.applicationContext
        if (!slots.tryAcquire()) {
            recycle(source, display)
            HikLog.w("CameraEvidence event=$eventId sample=$sample skipped=queue_full")
            return
        }
        val capturedAt = System.currentTimeMillis()
        worker.execute {
            try {
                val root = File(app.cacheDir, "camera-preview-evidence")
                val event = File(root, safeName(eventId))
                val target = File(event, safeName(sample))
                val newEvent = !event.isDirectory
                if (!target.exists()) {
                    val stage = File(root, ".pending")
                    stage.deleteRecursively()
                    if (!stage.mkdirs()) throw IOException("无法创建预览快照目录")
                    try {
                        val inputStatus = writeImage(source, File(stage, "source.jpg"))
                        val displayStatus = writeImage(display, File(stage, "display.jpg"))
                        val header = "event=${event.name} sample=${target.name} capturedAtMs=$capturedAt\n" +
                            "source=$inputStatus display=$displayStatus\n"
                        // 上限按 UTF-8 字节计算，完整保留最后一个字符。
                        val text = (header + metadata.take(MAX_METADATA_BYTES)).toByteArray(Charsets.UTF_8)
                        var length = minOf(text.size, MAX_METADATA_BYTES)
                        while (length < text.size && (text[length].toInt() and 0xc0) == 0x80) length--
                        File(stage, "metadata.txt").outputStream().use { it.write(text, 0, length) }
                        if (!event.isDirectory && !event.mkdirs()) throw IOException("无法创建预览事件目录")
                        if (!stage.renameTo(target)) throw IOException("无法保存预览快照")
                        target.setLastModified(capturedAt)
                        event.setLastModified(capturedAt)
                        HikLog.i("CameraEvidence event=$eventId sample=$sample source=$inputStatus display=$displayStatus")
                    } finally {
                        stage.deleteRecursively()
                    }
                    if (event !in exportPins) latestDirs(event).drop(SAMPLES_PER_EVENT).forEach { it.deleteRecursively() }
                }
                if (newEvent) prune(root)
            } catch (e: Exception) {
                HikLog.w("CameraEvidence event=$eventId sample=$sample save_failed", e)
            } finally {
                recycle(source, display)
                slots.release()
            }
        }
    }

    /** 测试页在后台归档。先固定最新样本，后续采集可与 ZIP 写入并行。 */
    fun appendToZip(context: Context, zip: ZipOutputStream): Int {
        val root = File(context.cacheDir, "camera-preview-evidence")
        val cutoff = System.currentTimeMillis() - maxAgeMs
        val samples = worker.submit(Callable {
            val result = linkedMapOf<File, List<File>>()
            for (event in prune(root, checkSamples = true)) {
                for (sample in latestDirs(event).filter { it.lastModified() >= cutoff }.take(SAMPLES_PER_EVENT)) {
                    val files = listOf("metadata.txt", "source.jpg", "display.jpg").map { File(sample, it) }.filter {
                        val limit = if (it.name == "metadata.txt") MAX_METADATA_BYTES else MAX_IMAGE_BYTES
                        it.isFile && it.length() in 1L..limit.toLong()
                    }
                    if (files.isNotEmpty()) result[sample] = files
                }
            }
            result.keys.map { it.parentFile }.distinct().forEach { exportPins[it] = (exportPins[it] ?: 0) + 1 }
            result
        }).get()
        try {
            var pairs = 0
            val lines = StringBuilder()
            val zone = ZoneId.systemDefault()
            val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(zone)
            for ((dir, files) in samples) {
                val path = "camera-preview/${dir.relativeTo(root).invariantSeparatorsPath}"
                var details = ""
                for (file in files) {
                    zip.putNextEntry(ZipEntry("$path/${file.name}"))
                    if (file.name == "metadata.txt") {
                        val bytes = file.readBytes()
                        zip.write(bytes)
                        details = indexFields.findAll(bytes.toString(Charsets.UTF_8)).joinToString(" ") { it.value }
                    } else file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                val names = files.map { it.name }
                if ("source.jpg" in names && "display.jpg" in names) pairs++
                val capturedAt = dir.lastModified()
                lines.appendLine("${timeFormat.format(Instant.ofEpochMilli(capturedAt))}  $path  ${names.joinToString()}  capturedAtMs=$capturedAt $details")
            }
            zip.putNextEntry(ZipEntry("camera-preview/index.txt"))
            val summary = buildString {
                appendLine("业务预览采样 ${samples.size} 组，其中 $pairs 组同时包含输入画面和小集屏幕。")
                appendLine("车机时区 $zone")
                append(lines)
                if (pairs == 0) appendLine("请在随包日志中按触发时间查找 CameraTrace，核对是否收到指令、打开预览并取得新帧。")
            }
            zip.write(summary.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            return pairs
        } finally {
            worker.execute {
                for (event in samples.keys.map { it.parentFile }.distinct()) {
                    val remaining = exportPins.getValue(event) - 1
                    if (remaining == 0) exportPins.remove(event) else exportPins[event] = remaining
                }
                prune(root)
            }
        }
    }

    private fun writeImage(bitmap: Bitmap?, file: File): String {
        if (bitmap == null) return "unavailable"
        var scaled: Bitmap? = null
        return try {
            val scale = minOf(1f, IMAGE_EDGE.toFloat() / maxOf(bitmap.width, bitmap.height))
            val image = if (scale < 1f) {
                Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1),
                    (bitmap.height * scale).roundToInt().coerceAtLeast(1), true).also { scaled = it }
            } else bitmap
            for (quality in intArrayOf(72, 45)) {
                val ok = file.outputStream().buffered().use { image.compress(Bitmap.CompressFormat.JPEG, quality, it) }
                if (ok && file.length() in 1L..MAX_IMAGE_BYTES.toLong()) return "${file.name} ${image.width}x${image.height}"
            }
            file.delete()
            "encode_or_size_limit"
        } catch (e: Exception) {
            file.delete()
            "failed_${e.javaClass.simpleName}"
        } finally {
            if (scaled !== bitmap) scaled?.recycle()
        }
    }

    private fun safeName(value: String): String = value.take(100).replace(unsafe, "_").ifEmpty { "unknown" }

    private fun latestDirs(dir: File): List<File> = dir.listFiles().orEmpty()
        .filter { it.isDirectory && !it.name.startsWith('.') }
        .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })

    private fun prune(root: File, checkSamples: Boolean = false): List<File> {
        File(root, ".pending").deleteRecursively()
        val cutoff = System.currentTimeMillis() - maxAgeMs
        val keep = mutableListOf<File>()
        for (event in latestDirs(root)) {
            if (event.lastModified() < cutoff || keep.size >= MAX_EVENTS) {
                if (event !in exportPins) event.deleteRecursively()
                continue
            }
            if (checkSamples && event !in exportPins) {
                val samples = latestDirs(event)
                val valid = samples.filter { it.lastModified() >= cutoff }.take(SAMPLES_PER_EVENT)
                if (valid.isEmpty()) {
                    event.deleteRecursively()
                    continue
                }
                if (valid.size < samples.size) {
                    (samples - valid.toSet()).forEach { it.deleteRecursively() }
                    event.setLastModified(valid.first().lastModified())
                }
            }
            keep += event
        }
        return keep
    }

    private fun recycle(source: Bitmap?, display: Bitmap?) {
        source?.recycle()
        if (display !== source) display?.recycle()
    }
}
