package com.fuji.xiaoji.camera

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** 图片与采样记录按轮持久化。压缩写盘可在页面退出后完成。 */
internal class CameraTestEvidence(private val app: Context, private val round: String) {
    companion object {
        private val io = Dispatchers.IO.limitedParallelism(1)
        private val writes = CoroutineScope(SupervisorJob() + io)
        // 仅在主线程维护等待 PixelCopy 的请求，写盘和归档在同一个串行队列完成。
        private val copies = mutableSetOf<CompletableDeferred<Unit>>()

        fun cleanupOnStartup(context: Context) {
            val app = context.applicationContext
            CameraPreviewEvidence.cleanupOnStartup(app)
            writes.launch {
                runCatching { pruneFieldFiles(app) }.onFailure { HikLog.w("摄像头诊断文件清理失败", it) }
            }
        }

        /** 只清理应用内摄像头诊断生成的文件。归档和写图也走同一个 IO 队列。 */
        private fun pruneFieldFiles(app: Context) {
            val cutoff = System.currentTimeMillis() - CameraPreviewEvidence.maxAgeMs
            for (name in listOf("hik-observations", "hik-legacy")) {
                for (run in File(app.filesDir, name).listFiles().orEmpty().filter { it.isDirectory }) {
                    val entries = run.listFiles() ?: continue
                    val expired = entries.filter { it.isFile && it.lastModified() < cutoff }
                    expired.forEach { it.delete() }
                    if (expired.size == entries.size && (expired.isNotEmpty() || run.lastModified() < cutoff)) run.delete()
                }
            }
            val hds = HikLogExporter.exportDir(app)
            for (dir in listOf(hds, File(hds.parentFile, "business-preview-share"))) {
                dir.listFiles().orEmpty().filter { it.isFile && it.name.startsWith("hik-") && it.lastModified() < cutoff }
                    .forEach { it.delete() }
            }
            app.cacheDir.listFiles().orEmpty()
                .filter { it.isFile && it.name.startsWith("hik-") && it.extension == "part" && it.lastModified() < cutoff }
                .forEach { it.delete() }
        }
    }

    private val root = File(app.filesDir, "hik-observations")
    private var folder = File(root, "${System.currentTimeMillis()}-$round")
    private var sequence = 0

    fun hasHistory() = root.listFiles()?.any { it.isDirectory } == true

    fun beginRun() {
        folder = File(root, "${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}")
        sequence = 0
        record("开始逐路自动测试")
        writes.launch { trimHistory() }
    }

    /** 保留最近四轮，另外保留最近一个拿到过回调原帧的历史轮次。 */
    private fun trimHistory() {
        val dirs = root.listFiles().orEmpty().filter { it.isDirectory }.sortedByDescending { it.name }
        val older = dirs.drop(4)
        val withFrame = older.firstOrNull { dir -> dir.listFiles().orEmpty().any { it.name.endsWith("-callback.png") } }
        older.filter { it != withFrame }.forEach { it.deleteRecursively() }
    }

    fun record(message: String) = record(folder, message)

    private fun record(dir: File, message: String) {
        HikLog.i(message)
        val timestamp = System.currentTimeMillis()
        writes.launch {
            runCatching {
                dir.mkdirs()
                File(dir, "samples.txt").appendText("$timestamp $message\n")
            }.onFailure { HikLog.e("采样记录写盘失败", it) }
        }
    }

    fun captureSurface(view: SurfaceView, label: String) {
        val dir = folder
        val bounds = view.holder.surfaceFrame
        if (bounds.width() <= 0 || bounds.height() <= 0 || !view.holder.surface.isValid) {
            record(dir, "$label 无有效 Surface")
            return
        }
        val bitmap = runCatching {
            Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
        }.getOrElse { record(dir, "$label 无法分配截图：${it.javaClass.simpleName}"); return }
        val name = "${++sequence}-$label.png"
        val done = CompletableDeferred<Unit>()
        copies += done
        fun complete() { copies.remove(done); done.complete(Unit) }
        try {
            PixelCopy.request(view, bitmap, { result ->
                if (result == PixelCopy.SUCCESS) save(dir, name, bitmap)
                else { bitmap.recycle(); record(dir, "$label PixelCopy code=$result") }
                complete()
            }, Handler(Looper.getMainLooper()))
        } catch (error: RuntimeException) {
            bitmap.recycle()
            record(dir, "$label PixelCopy 失败：${error.javaClass.simpleName}")
            complete()
        }
    }

    fun captureFrame(frame: Bitmap?, mode: CameraMode, label: String = "frame-${mode.name}") {
        if (frame == null || frame.isRecycled) { record("$label 无可用回调帧"); return }
        val copy = runCatching { frame.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        if (copy == null) { record("$label 复制回调帧失败"); return }
        save(folder, "${++sequence}-$label.png", copy)
    }

    private fun save(dir: File, name: String, bitmap: Bitmap) {
        writes.launch {
            val temp = File(dir, "$name.part")
            try {
                dir.mkdirs()
                temp.outputStream().buffered().use {
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("PNG 编码失败")
                }
                if (!temp.renameTo(File(dir, name))) throw IOException("图片写盘失败")
                HikLog.i("保存 ${dir.name}/$name ${bitmap.width}x${bitmap.height}")
            } catch (e: Exception) {
                record(dir, "$name 保存失败：${e.javaClass.simpleName}")
            } finally {
                temp.delete()
                bitmap.recycle()
            }
        }
    }

    suspend fun awaitCaptures() {
        if (withTimeoutOrNull(2_000) { copies.toList().forEach { it.await() }; true } == null)
            record("等待 Surface 截图超时")
        // 已排队的 PNG 写盘先完成。
        withContext(io) { Unit }
    }

    data class Export(val file: File, val previewPairs: Int)

    suspend fun archive(report: String, businessOnly: Boolean = false): Export {
        CameraPreviewEvidence.awaitCopiesForExport()
        if (!businessOnly) awaitCaptures()
        return withContext(io) {
            pruneFieldFiles(app)
            val hdsDir = HikLogExporter.exportDir(app)
            // 两种分享各自轮转，导出业务快照时不会清理厂家直显的历史 ZIP。
            val exportDir = if (businessOnly) {
                File(hdsDir.parentFile, "business-preview-share").apply { mkdirs() }
            } else hdsDir
            val time = System.currentTimeMillis()
            val prefix = if (businessOnly) "hik-preview" else "hik-test"
            val zip = File(exportDir, "$prefix-$round-$time.zip")
            val tmp = File(app.cacheDir, "hik-$round-$time.part")
            try {
                val pairs = ZipOutputStream(tmp.outputStream().buffered()).use { out ->
                    fun add(file: File, path: String) {
                        out.putNextEntry(ZipEntry(path))
                        file.inputStream().use { it.copyTo(out) }
                        out.closeEntry()
                    }
                    if (!businessOnly) {
                        // 旧版仅在旧 ZIP 内留存首轮原帧，趁日志清理前找回仍在设备上的图片。
                        recoverLegacyImages(exportDir, out)
                        for (run in root.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }) {
                            run.listFiles().orEmpty().filter { it.isFile && it.extension in setOf("png", "txt") }
                                .forEach { add(it, "runs/${run.name}/${it.name}") }
                        }
                    }
                    HikLogExporter.collect(app, report, null, exportDir).forEach { add(it, it.name) }
                    CameraPreviewEvidence.appendToZip(app, out)
                }
                tmp.copyTo(zip)
                Export(zip, pairs)
            } catch (e: Exception) {
                zip.delete()
                throw e
            } finally {
                tmp.delete()
            }
        }
    }

    private fun recoverLegacyImages(dir: File, out: ZipOutputStream) {
        val image = Regex("""\d+-Camera0[1-4]-(?:callback|surface)\.jpg""")
        val recovered = File(app.filesDir, "hik-legacy")
        val oldName = Regex("""hik-test-([a-f0-9]{8})-\d+\.zip""")
        for (file in dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }) {
            val roundId = oldName.matchEntire(file.name)?.groupValues?.get(1) ?: continue
            val archive = runCatching { ZipFile(file) }.getOrNull() ?: continue
            archive.use { old ->
                for (entry in old.entries().asSequence()) {
                    if (!image.matches(entry.name) || entry.size !in 1L..16_777_216L) continue
                    val saved = File(File(recovered, roundId), entry.name)
                    if (saved.isFile) continue
                    saved.parentFile?.mkdirs()
                    val temp = File(saved.path + ".part")
                    try {
                        old.getInputStream(entry).use { input -> temp.outputStream().use { input.copyTo(it) } }
                        if (temp.length() != entry.size || !temp.renameTo(saved)) throw IOException("图片不完整")
                        saved.setLastModified(file.lastModified())
                    } catch (e: Exception) {
                        HikLog.e("找回 ${entry.name} 失败", e)
                    } finally { temp.delete() }
                }
            }
        }
        for (run in recovered.listFiles().orEmpty()) {
            for (saved in run.listFiles().orEmpty().filter { image.matches(it.name) }) {
                out.putNextEntry(ZipEntry("legacy/${run.name}/${saved.name}"))
                saved.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
    }
}
