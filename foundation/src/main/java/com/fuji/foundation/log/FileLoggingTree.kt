package com.fuji.foundation.log

import android.content.Context
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import timber.log.Timber

/**
 * 按天滚动的文件日志，写入 `externalFilesDir/logs/daily/<prefix>-yyyy-MM-dd.log`。
 *
 * - 所有文件操作都在单独的写线程中串行执行，不阻塞调用方；
 * - 启动时及跨天切换文件时清理超过 [retainDays] 天的旧日志（见 [LogRetention]），常驻进程也不会堆积；
 * - 低于 [minPriority] 的日志不写入文件。
 */
class FileLoggingTree(
    context: Context,
    private val prefix: String,
    private val retainDays: Long = 3,
    private val minPriority: Int = Log.VERBOSE,
) : Timber.Tree() {
    val logDir: File = logDir(context)
    private val timestampFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "file-logger").apply { isDaemon = true }
    }

    // 以下状态只在写线程中访问
    private var currentDate: LocalDate? = null
    private var writer: BufferedWriter? = null

    init {
        executor.execute {
            runCatching {
                logDir.mkdirs()
                deleteOldLogs(LocalDate.now())
            }
        }
    }

    override fun isLoggable(tag: String?, priority: Int): Boolean = priority >= minPriority

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        val now = LocalDateTime.now()
        val line = buildString {
            append(now.format(timestampFormat)).append(' ').append(levelOf(priority)).append('/')
            append(tag ?: prefix).append(": ").append(message)
            if (t != null) {
                append('\n').append(Log.getStackTraceString(t))
            }
            append('\n')
        }
        executor.execute {
            runCatching {
                val out = writerFor(now.toLocalDate())
                out.write(line)
                out.flush()
            }.onFailure { closeWriter() }
        }
    }

    /** 等待已提交的日志写完，用于崩溃等进程即将退出的场景。 */
    fun flush(timeoutMs: Long = 1000) {
        runCatching {
            executor.submit { runCatching { writer?.flush() } }.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    /** 当天日志文件，供日志上传等场景使用。 */
    fun todayLogFile(): File = File(logDir, LogRetention.fileName(prefix, LocalDate.now()))

    /** 当前保留的全部日志文件，按日期从新到旧排列。 */
    fun logFiles(): List<File> =
        logDir.listFiles()
            ?.mapNotNull { file -> LogRetention.parseDate(prefix, file.name)?.let { it to file } }
            ?.sortedByDescending { it.first }
            ?.map { it.second }
            .orEmpty()

    /** 后台线程调用。只在写队列中刷新并固定句柄及长度，调用方须关闭快照。 */
    fun captureSnapshot(): LogSnapshot? = executor.submit<LogSnapshot?> {
        writer?.flush()
        val files = logFiles()
        if (files.isEmpty()) null else LogSnapshot.capture(files)
    }.get()

    private fun writerFor(date: LocalDate): BufferedWriter {
        val existing = writer
        if (existing != null && date == currentDate) {
            return existing
        }
        // 跨天：关闭旧文件，顺带清理过期日志
        val rollover = currentDate != null
        closeWriter()
        if (rollover) {
            deleteOldLogs(date)
        }
        logDir.mkdirs()
        val file = File(logDir, LogRetention.fileName(prefix, date))
        return BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8)).also {
            writer = it
            currentDate = date
        }
    }

    private fun closeWriter() {
        runCatching { writer?.close() }
        writer = null
        currentDate = null
    }

    private fun deleteOldLogs(today: LocalDate) {
        logDir.listFiles()?.forEach { file ->
            if (LogRetention.isExpired(prefix, file.name, today, retainDays)) {
                file.delete()
            }
        }
    }

    private fun levelOf(priority: Int) = when (priority) {
        Log.ASSERT -> "A"
        Log.ERROR -> "E"
        Log.WARN -> "W"
        Log.INFO -> "I"
        Log.DEBUG -> "D"
        Log.VERBOSE -> "V"
        else -> "U"
    }

    companion object {
        fun logDir(context: Context): File =
            context.getExternalFilesDir(null)?.let { File(it, "logs/daily") }
                ?: File(context.filesDir, "logs/daily")
    }
}
