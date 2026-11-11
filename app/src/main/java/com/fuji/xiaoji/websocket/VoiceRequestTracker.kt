package com.fuji.xiaoji.websocket

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 请求到指令的有界追踪，不保存识别文本；无 requestId 的推送不能冒充某轮响应。 */
internal class VoiceRequestTracker {
    data class Record(val id: String, val stage: String, val outcome: String, val atMillis: Long)
    private data class Entry(var record: Record, val receipt: CompletableDeferred<String> = CompletableDeferred())
    private val entries = linkedMapOf<String, Entry>()
    private val mutableRecords = MutableStateFlow<List<Record>>(emptyList())
    val records = mutableRecords.asStateFlow()
    @Synchronized fun begin(id: String) {
        if (entries.size >= 100) {
            val first = entries.keys.first()
            entries.remove(first)?.receipt?.cancel()
        }
        entries[id] = Entry(Record(id, "sending", "正在上报识别结果", System.currentTimeMillis()))
        publish()
    }
    @Synchronized fun submitted(id: String, correlated: Boolean = true) {
        val entry = entries[id] ?: return
        if (entry.record.stage == "sending") {
            if (correlated) update(entry, "waiting", "HTTP 已接受，等待关联指令")
            else update(entry, "unlinked", "HTTP 已接受；服务端关联协议未启用，请查看独立下发记录")
        }
    }
    @Synchronized fun received(id: String?, messageId: String) {
        val entry = entries[id] ?: return
        if (entry.record.stage !in setOf("sending", "waiting")) return
        update(entry, "received", "已收到关联指令")
        entry.receipt.complete(messageId)
    }
    suspend fun awaitReceipt(id: String): String = synchronized(this) { entries.getValue(id).receipt }.await()
    @Synchronized fun canExecute(id: String?): Boolean = entries[id]?.record?.stage !in setOf("cancelled", "timeout", "failed")
    @Synchronized fun finished(id: String?, outcome: String, success: Boolean) {
        val entry = entries[id] ?: return
        if (entry.record.stage in setOf("cancelled", "timeout")) return
        update(entry, if (success) "completed" else "failed", outcome)
    }
    @Synchronized fun cancel(id: String, reason: String = "cancelled", includeReceived: Boolean = false) {
        val entry = entries[id] ?: return
        if (entry.record.stage !in setOf("sending", "waiting") && !(includeReceived && entry.record.stage in setOf("received", "unlinked"))) return
        update(entry, reason, if (reason == "timeout") "等待关联指令超时" else "请求已取消")
        entry.receipt.cancel()
    }
    private fun update(entry: Entry, stage: String, outcome: String) {
        entry.record = entry.record.copy(stage = stage, outcome = outcome, atMillis = System.currentTimeMillis())
        publish()
    }
    private fun publish() { mutableRecords.value = entries.values.map { it.record } }
    companion object { val shared = VoiceRequestTracker() }
}
