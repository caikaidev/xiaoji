package com.fuji.xiaoji.diagnostics

import java.util.ArrayDeque

/** 纯诊断记录器：调用方显式传关联号，迟到回调不会被归入新一轮。只接收固定事件名和数字错误码。 */
class VoiceTraceJournal(
    private val processId: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val capacity: Int = 300,
    private val sink: (String) -> Unit = {},
) {
    enum class Stage { INIT, AUTH, RESOURCE, WAKE_START, WAKE, RECORDING, IAT, ASSISTANT, ACTION, SESSION }
    private val entries = ArrayDeque<String>()

    init { require(capacity > 0) }

    fun startup(attempt: Int): String = "$processId/start-$attempt"
    fun session(session: Int): String = "$processId/round-$session"

    @Synchronized
    fun record(trace: String, stage: Stage, event: String, code: Int? = null) {
        // 不接收异常 message、识别文本或服务端原始响应，避免把凭据和用户输入带入分享文件。
        require(event.matches(Regex("[a-z_]+")))
        val line = "t=${clock()} trace=$trace stage=$stage event=$event" + (code?.let { " code=$it" } ?: "")
        entries.addLast(line)
        while (entries.size > capacity) entries.removeFirst()
        sink(line)
    }

    @Synchronized
    fun snapshot(): String = entries.joinToString("\n")
}
