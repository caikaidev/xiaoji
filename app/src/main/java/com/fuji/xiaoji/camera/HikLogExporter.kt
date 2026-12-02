package com.fuji.xiaoji.camera

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Process
import androidx.core.content.FileProvider
import com.fuji.foundation.Foundation
import com.fuji.foundation.log.FileLoggingTree
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 导出排查材料：没有 adb 时，通过系统分享把日志发到微信 / 邮件等。
 *
 * 导出内容：
 *  - 本进程 Logcat（含海康 SDK 自己的 HikCameraManager / HdsServiceManager 日志，这些不走 Timber）；
 *  - 状态快照（设备、HDS 服务、SDK 内部状态、帧统计、页面日志）；
 *  - 当前画面截图；
 *  - 小集当天的文件日志。
 */
object HikLogExporter {
    private val stampFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    fun exportDir(context: Context): File =
        File(FileLoggingTree.logDir(context).parentFile, "export").apply { mkdirs() }

    /** 在后台线程调用。返回生成的文件。 */
    fun collect(context: Context, status: String, frame: Bitmap?, dir: File = exportDir(context)): List<File> {
        // 只保留最近几次导出，避免堆积
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(12)?.forEach { it.delete() }
        val stamp = LocalDateTime.now().format(stampFormat)
        val files = mutableListOf<File>()

        File(dir, "hik-status-$stamp.txt").also {
            it.writeText(status + "\n\n===== 页面日志 =====\n" + HikLog.snapshot())
            files += it
        }
        dumpLogcat(File(dir, "hik-logcat-$stamp.txt"))?.let { files += it }
        frame?.let { saveFrame(it, File(dir, "hik-frame-$stamp.jpg")) }?.let { files += it }

        Foundation.fileLogger?.let { logger ->
            logger.flush()
            // 跨午夜上报时把昨晚事件对应的日志一起带上。
            val cutoff = System.currentTimeMillis() - CameraPreviewEvidence.maxAgeMs
            files += logger.logFiles().filter { it.isFile && it.lastModified() >= cutoff }
        }
        HikLog.i("导出完成: ${files.joinToString { "${it.name}(${it.length() / 1024}KB)" }}")
        return files
    }

    fun share(context: Context, files: List<File>) {
        val authority = "${context.packageName}.foundation.fileprovider"
        val uris = ArrayList<Uri>(files.map { FileProvider.getUriForFile(context, authority, it) })
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            putExtra(Intent.EXTRA_SUBJECT, "小集海康摄像头日志")
            clipData = ClipData.newRawUri(null, uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "导出海康摄像头日志").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    /** 保存一帧到导出目录（硬件位图先拷贝成软件位图再压缩）。 */
    fun saveFrame(frame: Bitmap, file: File): File? = runCatching {
        val soft = if (frame.config == Bitmap.Config.HARDWARE) frame.copy(Bitmap.Config.ARGB_8888, false) else frame
        try {
            file.outputStream().use { soft.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        } finally {
            if (soft !== frame) soft.recycle()
        }
        file
    }.onFailure { HikLog.e("保存截图失败", it) }.getOrNull()

    private fun dumpLogcat(file: File): File? = runCatching {
        // 应用只能读到自己进程的 Logcat，正好覆盖 SDK 日志
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "--pid=${Process.myPid()}")
            .redirectErrorStream(true)
            .redirectOutput(file)
            .start()
        if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly()
            file.appendText("\nLogcat 收集超时，以上为部分日志\n")
        }
        file
    }.onFailure { HikLog.e("读取 Logcat 失败", it) }.getOrNull()
}

