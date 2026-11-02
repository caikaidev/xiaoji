package com.fuji.foundation.log

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 上传专用文本归档。限制输入，过滤凭据，不改变原始本地日志。 */
object DiagnosticArchive {
    fun redact(text: String, secrets: List<String>): String {
        var safe = text
        secrets.filter { it.length >= 4 }.sortedByDescending { it.length }.forEach {
            safe = safe.replace(it, "[REDACTED]")
        }
        safe = safe.replace(Regex("(?i)Bearer\\s+[^\\s\"',;]+"), "Bearer [REDACTED]")
        // URL 整体隐藏，避免 query、userinfo 和路径中的凭据泄露。
        safe = safe.replace(Regex("(?i)(?:https?|wss?)://[^\\s\"'<>]+"), "[URL REDACTED]")
        return safe.replace(Regex("(?i)([\"']?(?:access_?token|api_?key|api_?secret|password|authorization|token)[\"']?\\s*[:=]\\s*)[^\\r\\n,}]+"), "$1[REDACTED]")
    }

    fun write(file: File, entries: Map<String, String>, secrets: List<String>): File {
        require(entries.size <= 20) { "日志条目过多" }
        require(entries.values.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() } <= 12L * 1024 * 1024) { "日志过大，请使用本地导出" }
        try {
            ZipOutputStream(file.outputStream().buffered()).use { zip ->
                entries.forEach { (name, text) ->
                    require(name.matches(Regex("[a-zA-Z0-9_.-]+")))
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(redact(text, secrets).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
            require(file.length() <= 20L * 1024 * 1024) { "压缩日志超过 20 MiB" }
            return file
        } catch (e: Exception) { file.delete(); throw e }
    }
}
