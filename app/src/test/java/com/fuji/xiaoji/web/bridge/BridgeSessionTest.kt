package com.fuji.xiaoji.web.bridge

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BridgeSessionTest {
    private class Fixture {
        val sent = mutableListOf<JSONObject>()
        var clock = 0L
        var readyCount = 0
        val bridge = BridgeSession({ sent.add(it) }, { clock }, { readyCount++ })
        fun request(id: Int, method: String, params: JSONObject = JSONObject(), session: String = bridge.sessionId): String =
            JSONObject().put("v", 1).put("type", "request").put("id", "h5:$id")
                .put("sessionId", session).put("method", method).put("params", params).toString()
        fun ready() { bridge.receive(request(1, "bridge.ready")) }
        fun code() = sent.last().getJSONObject("error").getString("code")
    }

    @Test fun handshakeExposesCapabilitiesAndOnlyRunsOnce() {
        val f = Fixture()
        f.bridge.register("camera.getState") { _, done -> done(BridgeReply()) }
        val hello = f.request(1, "bridge.ready")
        f.bridge.receive(hello); f.bridge.receive(hello)
        assertEquals(1, f.readyCount)
        assertEquals(f.sent[0].toString(), f.sent[1].toString())
        assertTrue(f.sent[0].getJSONObject("result").getJSONArray("methods").toString().contains("camera.getState"))
    }

    @Test fun rejectsUnreadyStaleSessionUnknownMethodAndVersion() {
        val f = Fixture()
        f.bridge.receive(f.request(1, "camera.open")); assertEquals("NOT_READY", f.code())
        f.ready()
        f.bridge.receive(f.request(2, "camera.open", session = "old")); assertEquals("SESSION_EXPIRED", f.code())
        f.bridge.receive(f.request(2, "unknown")); assertEquals("METHOD_NOT_FOUND", f.code())
        f.bridge.receive(f.request(3, "unknown").replace("\"v\":1", "\"v\":2")); assertEquals("UNSUPPORTED_VERSION", f.code())
    }

    @Test fun duplicateDoesNotExecuteSideEffectTwiceAndConflictingIdFails() {
        val f = Fixture()
        val executionIds = mutableListOf<String>()
        f.bridge.registerWithId("camera.open") { id, _, done ->
            executionIds.add(id)
            done(BridgeReply())
        }
        f.ready()
        val request = f.request(2, "camera.open")
        f.bridge.receive(request); f.bridge.receive(request)
        assertEquals(listOf("h5:2"), executionIds)
        f.bridge.receive(f.request(2, "camera.close")); assertEquals("DUPLICATE_ID", f.code())
    }

    @Test fun evictedRequestsCannotExecuteAgain() {
        val f = Fixture(); var count = 0
        f.bridge.register("test") { _, done -> count++; done(BridgeReply()) }
        f.ready()
        for (n in 2..80) f.bridge.receive(f.request(n, "test"))
        f.bridge.receive(f.request(2, "test"))
        assertEquals(79, count); assertEquals("STALE_REQUEST", f.code())
    }

    @Test fun pendingDuplicateAndLateCompletionAreIgnoredAfterReset() {
        val f = Fixture(); var count = 0; var complete: ((BridgeReply) -> Unit)? = null
        f.bridge.register("slow") { _, done -> count++; complete = done }
        f.ready(); val request = f.request(2, "slow")
        f.bridge.receive(request); f.bridge.receive(request); assertEquals(1, count)
        f.bridge.reset(); val before = f.sent.size
        complete!!(BridgeReply()); assertEquals(before, f.sent.size); assertFalse(f.bridge.ready)
    }

    @Test fun nativeRequestChecksSessionAndCompletesOnce() {
        val f = Fixture(); f.ready(); var count = 0
        f.bridge.request("h5.method", JSONObject()) { assertEquals("yes", it.result!!.getString("answer")); count++ }
        val response = JSONObject().put("v", 1).put("type", "response").put("id", "native:1")
            .put("sessionId", "wrong").put("ok", true).put("result", JSONObject().put("answer", "yes"))
        f.bridge.receive(response.toString()); assertEquals(0, count)
        response.put("sessionId", f.bridge.sessionId)
        f.bridge.receive(response.toString()); f.bridge.receive(response.toString()); assertEquals(1, count)
    }

    @Test fun nativeTimeoutAndUnloadCompletePendingRequests() {
        val f = Fixture(); f.ready(); val errors = mutableListOf<String>()
        f.bridge.request("slow", JSONObject(), 100) { errors.add(it.error!!.code) }
        f.clock = 100; f.bridge.tick(); assertEquals(listOf("TIMEOUT"), errors)
        f.bridge.request("slow", JSONObject()) { errors.add(it.error!!.code) }
        f.bridge.reset(); assertEquals(listOf("TIMEOUT", "PAGE_UNLOADED"), errors)
    }

    @Test fun inboundTimeoutAndDoubleCallbackCannotProduceTwoReplies() {
        val f = Fixture(); var callback: ((BridgeReply) -> Unit)? = null
        f.bridge.register("slow") { _, done -> callback = done }
        f.ready(); f.bridge.receive(f.request(2, "slow")); f.clock = 30_001; f.bridge.tick()
        assertEquals("TIMEOUT", f.code()); val count = f.sent.size
        callback!!(BridgeReply()); assertEquals(count, f.sent.size)
    }

    @Test fun malformedAndOversizeInputDoesNotExecuteAnything() {
        val f = Fixture(); f.ready(); val count = f.sent.size
        listOf("not json", "[]", "x".repeat(40_000), "{\"type\":\"request\",\"id\":\"bad\"}").forEach(f.bridge::receive)
        assertEquals(count, f.sent.size)
        f.bridge.receive(f.request(2, "test").replace("\"params\":{}", "\"params\":[]"))
        assertEquals("INVALID_MESSAGE", f.code())
    }

    @Test fun errorsAreStructuredAndInternalDetailsAreNotExposed() {
        val f = Fixture()
        f.bridge.register("invalid") { _, _ -> throw BridgeFailure("INVALID_PARAMS", "模式无效") }
        f.bridge.register("crash") { _, _ -> error("secret") }
        f.ready(); f.bridge.receive(f.request(2, "invalid")); assertEquals("INVALID_PARAMS", f.code())
        f.bridge.receive(f.request(3, "crash")); assertEquals("INTERNAL_ERROR", f.code())
        assertFalse(f.sent.last().toString().contains("secret"))
    }
}
