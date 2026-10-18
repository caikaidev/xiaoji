package com.fuji.foundation.log

import android.content.Context
import android.util.Log
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import timber.log.Timber

/**
 * 按天滚动的文件日志，写入 `externalFilesDir/logs/daily/<prefix>-yyyy-MM-dd.log`。
 * 启动时清理超过 [retainDays] 天的旧日志。
 */
class FileLoggingTree(
    context: Context,
    private val prefix: String,
    private val retainDays: Long = 3,
) : Timber.Tree() {
    val logDir: File = logDir(context)
    private val dayFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val timestampFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "file-logger").apply { isDaemon = true }
    }
    private val lock = Any()
    @Volatile private var currentDate: LocalDate = LocalDate.now()
    @Volatile private var currentFile: File = fileFor(currentDate)

    init {
        if (!logDir.exists()) {
            logDir.mkdirs()
        }
        deleteOldLogs()
    }

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        val level = when (priority) {
            Log.ASSERT -> "A"
            Log.ERROR -> "E"
            Log.WARN -> "W"
            Log.INFO -> "I"
            Log.DEBUG -> "D"
            Log.VERBOSE -> "V"
            else -> "U"
        }
        val timestamp = LocalDateTime.now().format(timestampFormat)
        val nowDate = LocalDate.now()
        val logFile = if (nowDate == currentDate) {
            currentFile
        } else {
            synchronized(lock) {
                if (nowDate != currentDate) {
                    currentDate = nowDate
                    currentFile = fileFor(nowDate)
                }
                currentFile
            }
        }
        val line = buildString {
            append(timestamp).append(' ').append(level).append('/')
            append(tag ?: prefix).append(": ").append(message)
            if (t != null) {
                append('\n').append(Log.getStackTraceString(t))
            }
            append('\n')
        }
        writer.execute {
            runCatching { logFile.appendText(line) }
        }
    }

    /** 当天日志文件，供日志上传等场景使用。 */
    fun todayLogFile(): File = fileFor(LocalDate.now())

    private fun fileFor(date: LocalDate) = File(logDir, "$prefix-${date.format(dayFormat)}.log")

    private fun deleteOldLogs() {
        val cutoff = LocalDate.now().minusDays(retainDays - 1)
        val namePrefix = "$prefix-"
        logDir.listFiles()?.forEach { file ->
            val name = file.name
            if (!name.startsWith(namePrefix) || !name.endsWith(".log")) {
                return@forEach
            }
            val datePart = name.removePrefix(namePrefix).removeSuffix(".log")
            val fileDate = runCatching { LocalDate.parse(datePart, dayFormat) }.getOrNull()
            if (fileDate != null && fileDate.isBefore(cutoff)) {
                file.delete()
            }
        }
    }

    companion object {
        fun logDir(context: Context): File =
            context.getExternalFilesDir(null)?.let { File(it, "logs/daily") }
                ?: File(context.filesDir, "logs/daily")
    }
}
