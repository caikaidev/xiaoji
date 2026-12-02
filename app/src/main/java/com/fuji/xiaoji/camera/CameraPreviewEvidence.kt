package com.fuji.xiaoji.camera

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt

/** 业务预览快照缓存在本机，供摄像头现场测试页导出和分享。 */
internal object CameraPreviewEvidence {
    private const val MAX_EVENTS = 6
    private const val SAMPLES_PER_EVENT = 3
    private const val MAX_IMAGE_BYTES = 96 * 1024
    private const val MAX_METADATA_BYTES = 4 * 1024
    private const val IMAGE_EDGE = 640
    private val maxAgeMs = TimeUnit.DAYS.toMillis(1)
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "camera-preview-evidence").apply { isDaemon = true }
    }
    private val slots = Semaphore(4)
    private val unsafe = Regex("[^A-Za-z0-9_-]")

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
                        HikLog.i("CameraEvidence event=$eventId sample=$sample source=$inputStatus display=$displayStatus")
                    } finally {
                        stage.deleteRecursively()
                    }
                    latestDirs(event).drop(SAMPLES_PER_EVENT).forEach { it.deleteRecursively() }
                }
                prune(root)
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
        val files = worker.submit(Callable {
            prune(root).flatMap { event ->
                latestDirs(event).take(SAMPLES_PER_EVENT).flatMap { sample ->
                    listOf("metadata.txt", "source.jpg", "display.jpg").mapNotNull { name ->
                        val file = File(sample, name)
                        val limit = if (name == "metadata.txt") MAX_METADATA_BYTES else MAX_IMAGE_BYTES
                        if (!file.isFile || file.length() !in 1L..limit.toLong()) return@mapNotNull null
                        try {
                            "camera-preview/${event.name}/${sample.name}/$name" to file.readBytes()
                        } catch (e: IOException) {
                            HikLog.w("CameraEvidence read_failed file=${file.name}", e)
                            null
                        }
                    }
                }
            }
        }).get()
        for ((name, bytes) in files) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
        val samples = files.groupBy({ it.first.substringBeforeLast('/') }, { it.first.substringAfterLast('/') })
        val pairs = samples.values.count { "source.jpg" in it && "display.jpg" in it }
        val index = buildString {
            appendLine("业务预览采样 ${samples.size} 组，其中 $pairs 组同时包含输入画面和小集屏幕。")
            for ((path, names) in samples) appendLine("$path  ${names.joinToString()}")
            if (pairs == 0) {
                appendLine("在摄像头现场测试页点「业务预览诊断」→「等待真实转向/报警」，再触发车辆信号。")
                appendLine("厂家逐路测试图片可从「导出测试结果和业务快照」取得。")
            }
        }
        zip.putNextEntry(ZipEntry("camera-preview/index.txt"))
        zip.write(index.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        return pairs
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

    private fun prune(root: File): List<File> {
        // 先前进程在压缩中被结束时可能留有尚未提交的截图。
        File(root, ".pending").deleteRecursively()
        val cutoff = System.currentTimeMillis() - maxAgeMs
        val (keep, expired) = latestDirs(root).partition { it.lastModified() >= cutoff }
        (expired + keep.drop(MAX_EVENTS)).forEach { it.deleteRecursively() }
        return keep.take(MAX_EVENTS)
    }

    private fun recycle(source: Bitmap?, display: Bitmap?) {
        source?.recycle()
        if (display !== source) display?.recycle()
    }
}
