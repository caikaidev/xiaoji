package com.fuji.xiaoji.diagnostics

import java.util.UUID
import timber.log.Timber

/** 结构化事件与现有每日文件日志共用写入通道；不参与语音状态转换。 */
object VoiceDiagnostics {
    const val TAG = "VoiceDiag"
    val journal = VoiceTraceJournal(UUID.randomUUID().toString().take(8), sink = {
        Timber.tag(TAG).i("%s", it)
    })

    /** 只提取 SDK / HTTP 的数字错误码，不导出原始错误文字。 */
    fun errorCode(message: String): Int? =
        Regex("[（(](-?\\d+)[）)]").find(message)?.groupValues?.get(1)?.toIntOrNull()
}
