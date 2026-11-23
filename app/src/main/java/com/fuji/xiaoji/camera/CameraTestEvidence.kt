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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 每轮独立的观察截图。导出等待已请求的截图写完，连同当天日志放进一个 ZIP。 */
internal class CameraTestEvidence(private val app: Context, private val scope: CoroutineScope, private val round: String) {
    private val folder = File(app.cacheDir, "hik-observations/$round")
    private val pending = mutableListOf<CompletableDeferred<Unit>>()
    private var sequence = 0

    fun captureSurface(view: SurfaceView, label: String) {
        if (view.width <= 0 || view.height <= 0 || !view.holder.surface.isValid) {
            HikLog.w("直显 $label 无有效 Surface 可截图")
            return
        }
        val bitmap = Bitmap.createBitmap(640, (640.0 * view.height / view.width).toInt().coerceIn(1, 1280), Bitmap.Config.ARGB_8888)
        val done = CompletableDeferred<Unit>()
        pending += done
        try {
            PixelCopy.request(view, bitmap, { result ->
                if (result == PixelCopy.SUCCESS) save(label, bitmap, done)
                else {
                    bitmap.recycle()
                    done.complete(Unit)
                    HikLog.w("直显 $label PixelCopy 失败 code=$result")
                }
            }, Handler(Looper.getMainLooper()))
        } catch (error: RuntimeException) {
            bitmap.recycle()
            done.complete(Unit)
            HikLog.e("直显截图失败", error)
        }
    }

    fun captureFrame(frame: Bitmap?, mode: CameraMode, label: String = "frame-${mode.name}") {
        val copy = runCatching { frame?.takeUnless { it.isRecycled }?.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        if (copy == null) { HikLog.w("人工观察时尚无业务帧"); return }
        val done = CompletableDeferred<Unit>()
        pending += done
        save(label, copy, done)
    }

    private fun save(label: String, bitmap: Bitmap, done: CompletableDeferred<Unit>) {
        val name = "${++sequence}-$label.jpg"
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    folder.mkdirs()
                    HikLogExporter.saveFrame(bitmap, File(folder, name))
                }
                if (saved != null) HikLog.i("观察截图 $name")
            } finally {
                bitmap.recycle()
                done.complete(Unit)
            }
        }
    }

    suspend fun awaitCaptures() { pending.toList().forEach { it.await() } }

    suspend fun archive(report: String): File {
        awaitCaptures()
        return withContext(Dispatchers.IO) {
            val files = HikLogExporter.collect(app, report, null) + folder.listFiles().orEmpty().toList()
            val zip = File(HikLogExporter.exportDir(app), "hik-test-$round-${System.currentTimeMillis()}.zip")
            ZipOutputStream(zip.outputStream().buffered()).use { out ->
                for (file in files) {
                    out.putNextEntry(ZipEntry(file.name))
                    file.inputStream().use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
            zip
        }
    }

    fun clean() { folder.deleteRecursively() }
}
