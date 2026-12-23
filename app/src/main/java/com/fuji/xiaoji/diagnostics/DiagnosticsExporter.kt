package com.fuji.xiaoji.diagnostics

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.fuji.foundation.Foundation
import com.fuji.foundation.log.FileLoggingTree
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.device.AppDeviceIdentity
import com.fuji.xiaoji.voice.VoiceController
import com.fuji.xiaoji.phone.CellularCallDiagnostics
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 导出结构化事件及本机来电听写记录。 */
object DiagnosticsExporter {
    private const val MAX_TAIL_BYTES = 1024 * 1024
    private val wsBusinessLine = Regex(
        """^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} [A-Z]/(?:WsReceive: event=|WsCommand: event=|DialDiag: |WsDiag: (?:state=|event=))"""
    )

    fun statusSnapshot(): String {
        val state = VoiceController.state.value
        val panel = VoiceController.panel.value
        val identity = AppDeviceIdentity.cachedRecord()
        return """
            小集语音诊断
            flavor=${BuildConfig.FLAVOR} clientType=${BuildConfig.CLIENT_TYPE.ifBlank { "terminal(default)" }}
            equipCode=${identity?.equipCode ?: "uninitialized"} equipUuid=${identity?.uuid ?: "uninitialized"} hasAndroidId=${identity?.androidId?.isNotBlank() ?: false}
            version=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})
            device=${Build.MANUFACTURER} ${Build.MODEL}
            android=${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT}
            status=${state.status}
            wakeCount=${state.lastWake?.count ?: 0}
            panelSession=${panel?.session ?: "none"}
            panelPhase=${panel?.phase ?: "none"}
            websocket=${ServerWebSocket.state.value}
            wsCommandAck=${BuildConfig.WS_COMMAND_ACK}
            hasError=${state.error != null}
            导出范围：最近三个日志文件各末尾 1 MiB 中的 VoiceDiag / WsDiag / WsVoiceDiag 事件，以及当前进程最近 300 条事件。
            阶段：AUTH=授权，WAKE_START=会话启动，RECORDING=录音，IAT=听写。
            关联：start-N 表示初始化批次；round-N 表示一次唤醒，进程前缀区分重启。
            来电记录：call-diagnostics.txt 为最近结果。xiaoji-call-transcript-* 保存最终识别文本及口令判定，按 call 编号与 CellularCallDiag 事件关联。
            拨号记录：DialDiag 记录页面电话链接和 WS 拨号指令的处理结果。
            WS 记录：ws-business-* 包含每个保留日志文件中的收包、校验、执行和回执事件，使用 id 关联。
            不附带录音、通讯录数据、配置密钥或原始 SDK 日志。文件事件可能与内存事件重复。
        """.trimIndent()
    }

    /** 在 IO 线程整理，完成 ZIP 后才返回；保留最近五次导出。 */
    @Synchronized
    fun collect(context: Context, snapshot: String): File {
        val dir = File(FileLoggingTree.logDir(context).parentFile, "voice-export").apply { mkdirs() }
        dir.listFiles()?.filter { it.extension == "zip" }?.sortedByDescending { it.lastModified() }
            ?.drop(4)?.forEach { it.delete() }
        val file = File(dir, "voice-diagnostics-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}.zip")
        try {
            Foundation.fileLogger?.flush()
            val callLog = CellularCallDiagnostics.recognitionLog(context)
            callLog.flush()
            ZipOutputStream(file.outputStream().buffered()).use { zip ->
                fun entry(name: String, text: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                entry("status.txt", snapshot)
                entry("call-diagnostics.txt", CellularCallDiagnostics.snapshot(context))
                callLog.logFiles().take(3).forEach { log ->
                    entry(log.name, runCatching { readTail(log) }.getOrElse { "来电听写日志读取失败" })
                }
                entry("recent-events.txt", VoiceDiagnostics.journal.snapshot())
                Foundation.fileLogger?.logFiles()?.take(3)?.forEachIndexed { index, log ->
                    val events = runCatching { diagnosticTail(log) }.getOrElse { "日志片段读取失败" }
                    entry("persisted-$index.txt", events)
                    zip.putNextEntry(ZipEntry("ws-business-${log.name}"))
                    runCatching {
                        log.useLines { lines ->
                            lines.filter { wsBusinessLine.containsMatchIn(it) }.forEach { line ->
                                zip.write((line + "\n").toByteArray(Charsets.UTF_8))
                            }
                        }
                    }.onFailure { zip.write("WS 日志读取失败\n".toByteArray(Charsets.UTF_8)) }
                    zip.closeEntry()
                }
            }
            return file
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    private fun readTail(file: File): String = RandomAccessFile(file, "r").use { input ->
        val length = input.length()
        val start = (length - MAX_TAIL_BYTES).coerceAtLeast(0)
        input.seek(start)
        if (start > 0) input.readLine() // 丢弃不完整首行
        val bytes = ByteArray((length - input.filePointer).coerceAtLeast(0).toInt())
        input.readFully(bytes)
        bytes.toString(Charsets.UTF_8)
    }

    private fun diagnosticTail(file: File): String =
        readTail(file).lineSequence()
            .filter { it.contains("/${VoiceDiagnostics.TAG}: t=") || it.contains("/WsDiag: state=") ||
                it.contains("/WsDiag: url_save ") || it.contains("/WsVoiceDiag: event=") ||
                it.contains("/CellularCallDiag: ") || it.contains("/DialDiag: ") }.joinToString("\n")

    fun share(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.foundation.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("语音诊断", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "导出语音诊断")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
}

