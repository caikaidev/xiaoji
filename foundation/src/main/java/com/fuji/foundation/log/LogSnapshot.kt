package com.fuji.foundation.log

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 固定句柄及长度的只读快照；捕获时须与日志刷新、文件轮转串行，压缩可在其他线程执行。 */
class LogSnapshot private constructor(private val sources: List<Source>) : Closeable {
    private class Source(val name: String, val input: RandomAccessFile, val length: Long)

    /** 仅读取捕获时的字节数，追加日志不会改变本次归档，也不需要将整个文件读入内存。 */
    fun writeZip(target: File): File = writeZip(target) {}

    fun writeZip(target: File, appendEntries: (ZipOutputStream) -> Unit): File {
        try {
            ZipOutputStream(target.outputStream().buffered()).use { zip ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                for (source in sources) {
                    zip.putNextEntry(ZipEntry(source.name))
                    source.input.seek(0)
                    var remaining = source.length
                    while (remaining > 0) {
                        val read = source.input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (read < 0) throw EOFException("日志文件在快照后被截短")
                        zip.write(buffer, 0, read)
                        remaining -= read
                    }
                    zip.closeEntry()
                }
                appendEntries(zip)
            }
            return target
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    override fun close() {
        sources.forEach { runCatching { it.input.close() } }
    }

    companion object {
        fun capture(files: List<File>): LogSnapshot {
            val sources = mutableListOf<Source>()
            try {
                for (file in files) {
                    val input = RandomAccessFile(file, "r")
                    try {
                        sources += Source(file.name, input, input.length())
                    } catch (e: Exception) {
                        input.close()
                        throw e
                    }
                }
                return LogSnapshot(sources)
            } catch (e: Exception) {
                sources.forEach { runCatching { it.input.close() } }
                throw e
            }
        }
    }
}
