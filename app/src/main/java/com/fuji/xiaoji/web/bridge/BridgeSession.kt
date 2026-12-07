package com.fuji.xiaoji.web.bridge

import org.json.JSONObject
import java.util.UUID

class BridgeFailure(val code: String, override val message: String) : RuntimeException(message)
data class BridgeReply(val result: JSONObject? = null, val error: BridgeFailure? = null)

/** 纯协议层。所有调用串行在宿主主线程执行；不持有 Activity，不决定业务策略。 */
class BridgeSession(
    private val send: (JSONObject) -> Unit,
    private val now: () -> Long,
    private val onReady: () -> Unit = {},
) {
    private data class Incoming(val method: String, val params: String, val deadline: Long, var reply: JSONObject? = null)
    private data class Pending(val deadline: Long, val callback: (BridgeReply) -> Unit)
    private val handlers = linkedMapOf<String, (String, JSONObject, (BridgeReply) -> Unit) -> Unit>()
    private val incoming = linkedMapOf<String, Incoming>()
    private val pending = linkedMapOf<String, Pending>()
    var sessionId: String = UUID.randomUUID().toString()
        private set
    var ready = false
        private set
    private var lastIncoming = 0L
    private var nextOutgoing = 0L

    fun register(method: String, handler: (JSONObject, (BridgeReply) -> Unit) -> Unit) {
        registerWithId(method) { _, params, reply -> handler(params, reply) }
    }

    internal fun registerWithId(method: String, handler: (String, JSONObject, (BridgeReply) -> Unit) -> Unit) {
        require(method != "bridge.ready" && method !in handlers)
        handlers[method] = handler
    }

    fun reset() {
        ready = false
        sessionId = UUID.randomUUID().toString()
        incoming.clear()
        lastIncoming = 0
        nextOutgoing = 0
        val callbacks = pending.values.toList()
        pending.clear()
        callbacks.forEach { it.callback(BridgeReply(error = BridgeFailure("PAGE_UNLOADED", "页面会话已结束"))) }
    }

    fun receive(raw: String) {
        // 无法关联 id 的非法消息直接丢弃；调用方由超时结束，不回显原始输入。
        if (raw.length > MAX_MESSAGE_CHARS) return
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val id = msg.opt("id") as? String ?: return
        val type = msg.optString("type")
        if (type == "response") {
            if (msg.opt("v") != 1 || msg.optString("sessionId") != sessionId || !ready) return
            val p = pending[id] ?: return
            val ok = msg.opt("ok") as? Boolean ?: return
            val result = msg.optJSONObject("result")
            val error = msg.optJSONObject("error")
            if ((ok && result == null) || (!ok && error == null)) return
            pending.remove(id)
            p.callback(if (ok) BridgeReply(result) else BridgeReply(error = BridgeFailure(
                error!!.optString("code", "REMOTE_ERROR"), error.optString("message", "H5 调用失败"),
            )))
            return
        }
        if (type != "request" || !id.matches(Regex("h5:[1-9][0-9]{0,14}"))) return
        fun reject(code: String, message: String) = send(response(id, BridgeReply(error = BridgeFailure(code, message))))
        if (msg.opt("v") != 1) { reject("UNSUPPORTED_VERSION", "仅支持协议 v1"); return }
        val method = msg.opt("method") as? String
        val params = msg.optJSONObject("params")
        if (method == null || method.length > 80 || params == null) {
            reject("INVALID_MESSAGE", "method 和 params 必须有效"); return
        }
        val hello = method == "bridge.ready"
        if (!hello && (!ready || msg.optString("sessionId") != sessionId)) {
            reject(if (ready) "SESSION_EXPIRED" else "NOT_READY", "请重新握手"); return
        }
        val previous = incoming[id]
        if (previous != null) {
            if (previous.method != method || previous.params != params.toString()) {
                reject("DUPLICATE_ID", "同一 id 不得用于不同请求")
            } else previous.reply?.let(send)
            return
        }
        val sequence = id.substringAfter(':').toLong()
        if (sequence <= lastIncoming) { reject("STALE_REQUEST", "请求序号已过期"); return }
        if (incoming.values.count { it.reply == null } >= MAX_PENDING) { reject("BUSY", "未完成请求过多"); return }
        lastIncoming = sequence
        val entry = Incoming(method, params.toString(), now() + 30_000)
        incoming[id] = entry
        val token = sessionId
        val complete: (BridgeReply) -> Unit = { reply ->
            if (token == sessionId && entry.reply == null && incoming[id] === entry) {
                var outgoing = response(id, reply)
                if (outgoing.toString().length > MAX_MESSAGE_CHARS) {
                    outgoing = response(id, BridgeReply(error = BridgeFailure("PAYLOAD_TOO_LARGE", "回复超出长度限制")))
                }
                entry.reply = outgoing
                send(outgoing)
                trimCache()
            }
        }
        if (hello) {
            val wasReady = ready
            ready = true
            complete(BridgeReply(JSONObject()
                .put("sessionId", sessionId).put("protocolVersion", 1)
                .put("methods", org.json.JSONArray(listOf("bridge.ready") + handlers.keys))
                .put("maxMessageChars", MAX_MESSAGE_CHARS).put("maxPending", MAX_PENDING)))
            if (!wasReady) onReady()
            return
        }
        val handler = handlers[method]
        if (handler == null) { complete(BridgeReply(error = BridgeFailure("METHOD_NOT_FOUND", "未注册的方法"))); return }
        try { handler(id, params, complete) }
        catch (e: BridgeFailure) { complete(BridgeReply(error = e)) }
        catch (_: Exception) { complete(BridgeReply(error = BridgeFailure("INTERNAL_ERROR", "原生调用失败"))) }
    }

    fun request(method: String, params: JSONObject, timeoutMs: Long = 5_000, callback: (BridgeReply) -> Unit) {
        if (!ready || pending.size >= MAX_PENDING) {
            callback(BridgeReply(error = BridgeFailure(if (ready) "BUSY" else "NOT_READY", "H5 暂不可用")))
            return
        }
        val id = "native:${++nextOutgoing}"
        val message = envelope("request").put("id", id).put("method", method).put("params", params)
        if (message.toString().length > MAX_MESSAGE_CHARS) {
            callback(BridgeReply(error = BridgeFailure("PAYLOAD_TOO_LARGE", "请求超出长度限制")))
            return
        }
        pending[id] = Pending(now() + timeoutMs.coerceIn(100, 30_000), callback)
        send(message)
    }

    fun event(name: String, data: JSONObject) {
        val message = envelope("event").put("event", name).put("data", data)
        if (ready && message.toString().length <= MAX_MESSAGE_CHARS) send(message)
    }

    fun tick() {
        incoming.filterValues { it.reply == null && it.deadline <= now() }.forEach { (id, entry) ->
            val reply = response(id, BridgeReply(error = BridgeFailure("TIMEOUT", "原生处理超时")))
            entry.reply = reply
            send(reply)
        }
        trimCache()
        val expired = pending.filterValues { it.deadline <= now() }.keys.toList()
        expired.forEach { pending.remove(it)?.callback?.invoke(BridgeReply(error = BridgeFailure("TIMEOUT", "H5 回复超时"))) }
    }

    private fun trimCache() {
        while (incoming.size > MAX_CACHE) {
            val firstDone = incoming.entries.firstOrNull { it.value.reply != null } ?: break
            incoming.remove(firstDone.key)
        }
    }

    private fun envelope(type: String) = JSONObject().put("v", 1).put("type", type).put("sessionId", sessionId)
    private fun response(id: String, reply: BridgeReply) = envelope("response").put("id", id)
        .put("ok", reply.error == null).apply {
            if (reply.error == null) put("result", reply.result ?: JSONObject())
            else put("error", JSONObject().put("code", reply.error.code).put("message", reply.error.message))
        }

    companion object {
        const val MAX_MESSAGE_CHARS = 32_768
        const val MAX_PENDING = 32
        const val MAX_CACHE = 64
    }
}
