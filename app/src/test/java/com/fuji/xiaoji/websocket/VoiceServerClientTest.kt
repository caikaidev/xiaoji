package com.fuji.xiaoji.websocket

import com.fuji.foundation.websocket.WebSocketMessage
import com.fuji.foundation.websocket.WebSocketProblem
import com.fuji.foundation.websocket.WebSocketSendResult
import com.fuji.foundation.websocket.WebSocketState
import com.fuji.foundation.websocket.WebSocketStatus
import com.fuji.xiaoji.assistant.Command
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceServerClientTest {
    private class Fixture {
        val state = MutableStateFlow(WebSocketState(WebSocketStatus.CONNECTED, connectionId = 7))
        val revision = MutableStateFlow(0L)
        val messages = MutableSharedFlow<WebSocketMessage>(extraBufferCapacity = 16)
        val sent = mutableListOf<String>()
        var sendResult = WebSocketSendResult.ACCEPTED
        var instantReply = false
        var recoveryCalls = 0
        var recover: () -> Unit = {}
        val client = VoiceServerClient(state, messages, revision, { text, id ->
            assertEquals(7L, id)
            sent += text
            if (instantReply) messages.tryEmit(WebSocketMessage(id, response()))
            sendResult
        }, { "request-1" }, { 123L }, ensureConnected = {
            recoveryCalls++
            recover()
        })
        fun receive(id: String = "request-1", connectionId: Long = 7, say: String = "收到") {
            messages.tryEmit(WebSocketMessage(connectionId, response(id, say)))
        }
        fun response(id: String = "request-1", say: String = "收到") = JSONObject()
            .put("version", 1).put("type", "voice.response").put("requestId", id)
            .put("result", JSONObject().put("action", "reply").put("say", say)).toString()
    }

    @Test fun finalTextEnvelopeAndInstantResponse() = runTest {
        val f = Fixture(); f.instantReply = true
        val reply = f.client.request("你好", 0)
        val sent = JSONObject(f.sent.single())
        assertEquals("voice.request", sent.getString("type"))
        assertEquals("request-1", sent.getString("requestId"))
        assertEquals(1, sent.getInt("version"))
        assertEquals(123L, sent.getLong("timestamp"))
        assertEquals("你好", sent.getJSONObject("payload").getString("text"))
        assertEquals("iflytek.iat", sent.getJSONObject("payload").getString("source"))
        assertEquals(Command.Reply("收到"), (reply.decision as VoiceServerProtocol.Decision.Builtin).command)
    }

    @Test fun unrelatedAndOldConnectionResponsesAreIgnored() = runTest {
        val f = Fixture()
        val request = async { f.client.request("test", 0) }; runCurrent()
        f.receive("other"); f.receive(connectionId = 6); runCurrent()
        assertFalse(request.isCompleted)
        f.receive(); runCurrent()
        assertTrue(request.isCompleted)
        assertTrue(f.client.isCurrent(request.await()))
    }

    @Test fun duplicateResponseDoesNotReplaceFirstDecision() = runTest {
        val f = Fixture()
        val request = async { f.client.request("test", 0) }; runCurrent()
        f.receive(say = "first"); f.receive(say = "second"); runCurrent()
        val reply = request.await().decision as VoiceServerProtocol.Decision.Builtin
        assertEquals(Command.Reply("first"), reply.command)
    }

    @Test fun disconnectionFailsWithoutReplay() = runTest {
        val f = Fixture()
        val request = async { runCatching { f.client.request("test", 0) } }; runCurrent()
        f.state.value = WebSocketState(WebSocketStatus.RETRY_WAIT, connectionId = 8); runCurrent()
        assertTrue(request.await().exceptionOrNull() is VoiceServerException)
        f.state.value = WebSocketState(WebSocketStatus.CONNECTED, connectionId = 9)
        f.receive(); runCurrent()
        assertEquals(1, f.sent.size)
        assertEquals(1, f.recoveryCalls)
        assertEquals(0, f.messages.subscriptionCount.value)
    }

    @Test fun cancellationRemovesSubscriptionsAndLateResponseIsIgnored() = runTest {
        val f = Fixture()
        val request = async { f.client.request("test", 0) }; runCurrent()
        request.cancel(); runCurrent()
        f.receive(); runCurrent()
        assertTrue(request.isCancelled)
        assertEquals(0, f.messages.subscriptionCount.value)
        assertEquals(1, f.sent.size)
    }

    @Test fun responseTimeoutDoesNotResend() = runTest {
        val f = Fixture()
        val request = async { runCatching { f.client.request("test", 0) } }; runCurrent()
        advanceTimeBy(VoiceServerClient.RESPONSE_WAIT_MS); runCurrent()
        assertTrue(request.await().exceptionOrNull() is VoiceServerException)
        f.receive(); runCurrent()
        assertEquals(1, f.sent.size)
        assertEquals(0, f.messages.subscriptionCount.value)
    }

    @Test fun offlineWaitIsBoundedAndNeverSends() = runTest {
        val f = Fixture(); f.state.value = WebSocketState(WebSocketStatus.WAITING_NETWORK)
        val request = async { runCatching { f.client.request("test", 0) } }; runCurrent()
        advanceTimeBy(VoiceServerClient.CONNECT_WAIT_MS); runCurrent()
        val failure = request.await().exceptionOrNull() as VoiceServerException
        assertTrue(failure.userMessage.contains("没有可用网络"))
        assertTrue(f.sent.isEmpty())
    }

    @Test fun retryWaitStartsRecoveryBeforeWaitingAndSendsOnceAfterHandshake() = runTest {
        val f = Fixture()
        f.state.value = WebSocketState(WebSocketStatus.RETRY_WAIT, retryDelayMillis = 60_000)
        f.recover = {
            assertTrue(f.sent.isEmpty())
            f.state.value = WebSocketState(WebSocketStatus.CONNECTING, connectionId = 7)
        }
        f.instantReply = true
        val request = async { f.client.request("test", 0) }; runCurrent()
        assertEquals(1, f.recoveryCalls)
        assertEquals(WebSocketStatus.CONNECTING, f.state.value.status)
        advanceTimeBy(14_000); runCurrent()
        assertFalse(request.isCompleted)
        assertTrue(f.sent.isEmpty())
        f.state.value = WebSocketState(WebSocketStatus.CONNECTED, connectionId = 7); runCurrent()
        assertTrue(f.client.isCurrent(request.await()))
        assertEquals(1, f.sent.size)
        assertEquals(1, f.recoveryCalls)
    }

    @Test fun failedRecoveryTimesOutWithoutSendingOrRestartingAgain() = runTest {
        val f = Fixture()
        f.state.value = WebSocketState(WebSocketStatus.RETRY_WAIT)
        f.recover = { f.state.value = WebSocketState(WebSocketStatus.CONNECTING, connectionId = 7) }
        val request = async { runCatching { f.client.request("test", 0) } }; runCurrent()
        advanceTimeBy(VoiceServerClient.CONNECT_WAIT_MS); runCurrent()
        assertTrue(request.await().exceptionOrNull() is VoiceServerException)
        f.state.value = WebSocketState(WebSocketStatus.CONNECTED, connectionId = 7); runCurrent()
        assertEquals(1, f.recoveryCalls)
        assertTrue(f.sent.isEmpty())
    }

    @Test fun cancellationDuringRecoveryNeverSendsWhenConnectionReturns() = runTest {
        val f = Fixture()
        f.state.value = WebSocketState(WebSocketStatus.RETRY_WAIT)
        f.recover = { f.state.value = WebSocketState(WebSocketStatus.CONNECTING, connectionId = 7) }
        val request = async { f.client.request("test", 0) }; runCurrent()
        request.cancel(); runCurrent()
        f.state.value = WebSocketState(WebSocketStatus.CONNECTED, connectionId = 7); runCurrent()
        assertTrue(request.isCancelled)
        assertTrue(f.sent.isEmpty())
        assertEquals(0, f.messages.subscriptionCount.value)
    }

    @Test fun staleConfigurationDoesNotStartRecovery() = runTest {
        val f = Fixture()
        f.revision.value = 1
        f.state.value = WebSocketState(WebSocketStatus.RETRY_WAIT)
        assertTrue(runCatching { f.client.request("test", 0) }.isFailure)
        assertEquals(0, f.recoveryCalls)
        assertTrue(f.sent.isEmpty())
    }

    @Test fun blockedAuthenticationAndTlsFailuresAreReportedWithoutSending() = runTest {
        val f = Fixture()
        for ((problem, message) in listOf(
            WebSocketProblem.AUTHENTICATION to "拒绝授权",
            WebSocketProblem.TLS to "安全连接校验失败",
            WebSocketProblem.CONFIGURATION to "配置异常",
        )) {
            f.state.value = WebSocketState(WebSocketStatus.BLOCKED, problem)
            val failure = runCatching { f.client.request("test", 0) }.exceptionOrNull() as VoiceServerException
            assertTrue(failure.userMessage.contains(message))
        }
        assertTrue(f.sent.isEmpty())
    }

    @Test fun connectionBecomesReadyWithinWindow() = runTest {
        val f = Fixture(); f.state.value = WebSocketState(WebSocketStatus.CONNECTING, connectionId = 7)
        val request = async { f.client.request("test", 0) }; runCurrent()
        advanceTimeBy(1_000)
        f.state.value = WebSocketState(WebSocketStatus.CONNECTED, connectionId = 7); runCurrent()
        assertEquals(1, f.sent.size)
        f.receive(); runCurrent()
        assertTrue(f.client.isCurrent(request.await()))
    }

    @Test fun configurationChangeCancelsWhileWaitingForConnection() = runTest {
        val f = Fixture(); f.state.value = WebSocketState(WebSocketStatus.WAITING_NETWORK)
        val request = async { runCatching { f.client.request("test", 0) } }; runCurrent()
        f.revision.value = 1; runCurrent()
        assertTrue(request.isCompleted)
        assertTrue(request.await().isFailure)
        f.state.value = WebSocketState(WebSocketStatus.CONNECTED, connectionId = 7); runCurrent()
        assertTrue(f.sent.isEmpty())
    }

    @Test fun configurationChangeCancelsPendingResponse() = runTest {
        val f = Fixture()
        val request = async { runCatching { f.client.request("test", 0) } }; runCurrent()
        f.revision.value = 1; runCurrent()
        assertTrue(request.await().isFailure)
        assertEquals(0, f.messages.subscriptionCount.value)
    }

    @Test fun acceptedDecisionBecomesInvalidAfterConfigOrConnectionChange() = runTest {
        val f = Fixture(); f.instantReply = true
        val reply = f.client.request("test", 0)
        assertTrue(f.client.isCurrent(reply))
        f.revision.value = 1
        assertFalse(f.client.isCurrent(reply))
        f.revision.value = 0
        f.state.value = f.state.value.copy(connectionId = 8)
        assertFalse(f.client.isCurrent(reply))
    }

    @Test fun backpressureAndStoppedConnectionFailExplicitly() = runTest {
        val f = Fixture(); f.sendResult = WebSocketSendResult.BACKPRESSURE
        assertTrue(runCatching { f.client.request("test", 0) }.isFailure)
        f.sent.clear(); f.state.value = WebSocketState(WebSocketStatus.STOPPED)
        assertTrue(runCatching { f.client.request("test", 0) }.isFailure)
        assertTrue(f.sent.isEmpty())
    }

    @Test fun malformedMatchingResponseFailsSafely() = runTest {
        val f = Fixture()
        val request = async { runCatching { f.client.request("test", 0) } }; runCurrent()
        f.messages.emit(WebSocketMessage(7, """{"version":1,"type":"voice.response","requestId":"request-1","result":{"action":"run_script"}}"""))
        runCurrent()
        assertTrue(request.await().exceptionOrNull() is VoiceServerException)
    }
}
