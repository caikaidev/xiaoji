package com.fuji.foundation.websocket

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WebSocketManagerTest {
    private class FakeTransport : WebSocketTransport {
        class Socket(val listener: WebSocketTransport.Listener) : WebSocketTransport.Connection {
            var cancelled = false
            var queued = 0L
            var accept = true
            val sent = mutableListOf<String>()
            override fun send(text: String): Boolean { sent += text; return accept }
            override fun queueSize() = queued
            override fun cancel() { cancelled = true }
        }
        val sockets = mutableListOf<Socket>()
        override fun connect(config: WebSocketConfig, listener: WebSocketTransport.Listener) =
            Socket(listener).also { sockets += it }
    }

    private class Fixture(scope: TestScope) {
        val transport = FakeTransport()
        val manager = WebSocketManager(transport, scope.backgroundScope,
            { scope.testScheduler.currentTime }, jitter = { it })
        fun start() {
            manager.networkChanged("wifi")
            manager.start(WebSocketConfig("wss://example.com/ws", true))
        }
        val socket get() = transport.sockets.last()
        fun fail() = socket.listener.onFailure(WebSocketProblem.TRANSPORT)
    }

    @Test fun blankDisabledAndInvalidNeverDial() = runTest {
        val f = Fixture(this)
        f.manager.networkChanged("wifi")
        f.manager.start(WebSocketConfig())
        assertEquals(WebSocketStatus.DISABLED, f.manager.state.value.status)
        f.manager.start(WebSocketConfig(enabled = true))
        assertEquals(WebSocketStatus.NOT_CONFIGURED, f.manager.state.value.status)
        f.manager.start(WebSocketConfig("https://example.com", true))
        assertEquals(WebSocketStatus.BLOCKED, f.manager.state.value.status)
        assertTrue(f.transport.sockets.isEmpty())
    }

    @Test fun repeatedStartDoesNotDuplicateConnection() = runTest {
        val f = Fixture(this); f.start(); f.start()
        assertEquals(1, f.transport.sockets.size)
        f.socket.listener.onOpen()
        runCurrent(); advanceTimeBy(20_000); runCurrent()
        assertEquals(WebSocketStatus.CONNECTED, f.manager.state.value.status)
    }

    @Test fun offlinePausesRetryAndRecoveryConnectsOnce() = runTest {
        val f = Fixture(this); f.start(); f.fail(); runCurrent()
        f.manager.networkChanged(null)
        advanceTimeBy(120_000); runCurrent()
        assertEquals(WebSocketStatus.WAITING_NETWORK, f.manager.state.value.status)
        assertEquals(1, f.transport.sockets.size)
        f.manager.networkChanged("cell"); f.manager.networkChanged("cell")
        assertEquals(2, f.transport.sockets.size)
    }

    @Test fun changingNetworksInvalidatesOldCallbacks() = runTest {
        val f = Fixture(this); f.start()
        val old = f.socket
        f.manager.networkChanged("cell")
        assertTrue(old.cancelled)
        old.listener.onOpen()
        old.listener.onFailure(WebSocketProblem.AUTHENTICATION, 401, false)
        old.listener.onClosed(1008)
        assertEquals(WebSocketStatus.CONNECTING, f.manager.state.value.status)
        f.socket.listener.onOpen()
        assertEquals(WebSocketStatus.CONNECTED, f.manager.state.value.status)
    }

    @Test fun stopCancelsRetriesAndLateCallbacks() = runTest {
        val f = Fixture(this); f.start(); val old = f.socket
        f.fail(); runCurrent(); f.manager.stop()
        old.listener.onOpen(); old.listener.onFailure(WebSocketProblem.TRANSPORT)
        advanceTimeBy(120_000); runCurrent()
        assertEquals(WebSocketStatus.STOPPED, f.manager.state.value.status)
        assertEquals(1, f.transport.sockets.size)
        assertTrue(old.cancelled)
    }

    @Test fun configChangeReplacesConnectionAndDisableCancelsIt() = runTest {
        val f = Fixture(this); f.start(); val old = f.socket
        f.manager.start(WebSocketConfig("wss://other.example/ws", true))
        assertTrue(old.cancelled)
        assertEquals(2, f.transport.sockets.size)
        f.manager.start(WebSocketConfig("wss://other.example/ws", false))
        assertTrue(f.socket.cancelled)
        assertEquals(WebSocketStatus.DISABLED, f.manager.state.value.status)
    }

    @Test fun handshakeTimeoutSchedulesExactlyOneRetry() = runTest {
        val f = Fixture(this); f.start(); runCurrent()
        advanceTimeBy(15_000); runCurrent()
        assertEquals(WebSocketProblem.TIMEOUT, f.manager.state.value.problem)
        assertTrue(f.socket.cancelled)
        f.socket.listener.onFailure(WebSocketProblem.TRANSPORT)
        assertEquals(1, f.manager.state.value.retryAttempt)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(2, f.transport.sockets.size)
    }

    @Test fun unstableConnectionsBackOffToCap() = runTest {
        val f = Fixture(this); f.start()
        for (expected in listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L)) {
            f.socket.listener.onOpen(); f.fail(); runCurrent()
            assertEquals(expected, f.manager.state.value.retryDelayMillis)
            advanceTimeBy(expected); runCurrent()
        }
    }

    @Test fun stableConnectionResetsBackoff() = runTest {
        val f = Fixture(this); f.start(); f.fail(); runCurrent()
        advanceTimeBy(2_000); runCurrent()
        f.socket.listener.onOpen()
        advanceTimeBy(60_000)
        f.fail()
        assertEquals(1, f.manager.state.value.retryAttempt)
        assertEquals(2_000L, f.manager.state.value.retryDelayMillis)
    }

    @Test fun foregroundRecoverySkipsLongBackoffAndCancelsItsOldTimer() = runTest {
        val f = Fixture(this); f.start()
        for (wait in listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L)) {
            f.fail(); runCurrent(); advanceTimeBy(wait); runCurrent()
        }
        val old = f.socket
        f.fail(); runCurrent()
        assertEquals(60_000L, f.manager.state.value.retryDelayMillis)
        val before = f.transport.sockets.size
        f.manager.ensureConnected()
        f.manager.ensureConnected()
        assertEquals(before + 1, f.transport.sockets.size)
        assertEquals(WebSocketStatus.CONNECTING, f.manager.state.value.status)
        old.listener.onOpen()
        old.listener.onFailure(WebSocketProblem.AUTHENTICATION, 401, false)
        assertEquals(WebSocketStatus.CONNECTING, f.manager.state.value.status)
        f.socket.listener.onOpen()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(before + 1, f.transport.sockets.size)
        assertEquals(WebSocketStatus.CONNECTED, f.manager.state.value.status)
    }

    @Test fun foregroundRecoveryPreservesHandshakeDeadlineAndHealthyConnection() = runTest {
        val f = Fixture(this); f.start(); runCurrent()
        val connectingId = f.manager.state.value.connectionId
        advanceTimeBy(14_000)
        f.manager.ensureConnected()
        assertEquals(connectingId, f.manager.state.value.connectionId)
        assertEquals(1, f.transport.sockets.size)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(WebSocketProblem.TIMEOUT, f.manager.state.value.problem)
        f.manager.ensureConnected()
        f.socket.listener.onOpen()
        val connected = f.manager.state.value
        f.manager.ensureConnected()
        assertEquals(connected, f.manager.state.value)
        assertFalse(f.socket.cancelled)
        assertEquals(2, f.transport.sockets.size)
    }

    @Test fun failedForegroundRecoveryKeepsBackgroundBackoffProgress() = runTest {
        val f = Fixture(this); f.start(); f.fail(); runCurrent()
        assertEquals(1, f.manager.state.value.retryAttempt)
        f.manager.ensureConnected()
        f.fail(); runCurrent()
        assertEquals(2, f.manager.state.value.retryAttempt)
        assertEquals(4_000L, f.manager.state.value.retryDelayMillis)
    }

    @Test fun foregroundRecoveryCannotEnableStoppedDisabledOrUnconfiguredService() = runTest {
        val f = Fixture(this)
        f.manager.ensureConnected()
        assertEquals(WebSocketStatus.STOPPED, f.manager.state.value.status)
        f.manager.networkChanged("wifi")
        for (config in listOf(WebSocketConfig(), WebSocketConfig(enabled = true),
            WebSocketConfig("https://invalid.example", enabled = true))) {
            f.manager.start(config)
            val before = f.manager.state.value
            f.manager.ensureConnected()
            assertEquals(before, f.manager.state.value)
        }
        assertTrue(f.transport.sockets.isEmpty())
        f.start(); f.manager.stop(); f.manager.ensureConnected()
        assertEquals(WebSocketStatus.STOPPED, f.manager.state.value.status)
        assertEquals(1, f.transport.sockets.size)
        assertTrue(f.socket.cancelled)
    }

    @Test fun foregroundRecoveryDoesNotBypassAuthenticationTlsOrProtocolBlocks() = runTest {
        for (problem in listOf(WebSocketProblem.AUTHENTICATION, WebSocketProblem.TLS,
            WebSocketProblem.PROTOCOL)) {
            val f = Fixture(this); f.start()
            f.socket.listener.onFailure(problem, retryable = false)
            val blocked = f.manager.state.value
            f.manager.ensureConnected()
            advanceTimeBy(120_000); runCurrent()
            assertEquals(blocked, f.manager.state.value)
            assertEquals(1, f.transport.sockets.size)
        }
    }

    @Test fun offlineForegroundRecoveryWaitsForNetworkWithoutDuplicatingItsConnection() = runTest {
        val f = Fixture(this); f.start()
        f.manager.networkChanged(null)
        f.manager.ensureConnected()
        assertEquals(WebSocketStatus.WAITING_NETWORK, f.manager.state.value.status)
        assertEquals(1, f.transport.sockets.size)
        f.manager.networkChanged("cell")
        f.manager.ensureConnected()
        assertEquals(WebSocketStatus.CONNECTING, f.manager.state.value.status)
        assertEquals(2, f.transport.sockets.size)
    }

    @Test fun authFailureStaysBlockedAcrossNetworkChangesUntilManualRetry() = runTest {
        val f = Fixture(this); f.start()
        f.socket.listener.onFailure(WebSocketProblem.AUTHENTICATION, 401, false)
        f.manager.networkChanged("cell")
        advanceTimeBy(120_000); runCurrent()
        assertEquals(WebSocketStatus.BLOCKED, f.manager.state.value.status)
        assertEquals(1, f.transport.sockets.size)
        f.manager.reconnect()
        assertEquals(2, f.transport.sockets.size)
    }

    @Test fun normalRemoteCloseRetriesButPolicyCloseBlocks() = runTest {
        val f = Fixture(this); f.start(); f.socket.listener.onOpen()
        f.socket.listener.onClosed(1000)
        assertEquals(WebSocketStatus.RETRY_WAIT, f.manager.state.value.status)
        runCurrent(); advanceTimeBy(2_000); runCurrent()
        f.socket.listener.onClosed(1008)
        assertEquals(WebSocketStatus.BLOCKED, f.manager.state.value.status)
    }

    @Test fun offlineSendIsRejectedAndQueueAndMessageLimitsAreEnforced() = runTest {
        val f = Fixture(this)
        assertEquals(WebSocketSendResult.NOT_CONNECTED, f.manager.send("turn"))
        f.start(); f.socket.listener.onOpen()
        assertEquals(WebSocketSendResult.TOO_LARGE, f.manager.send("中".repeat(30_000)))
        f.socket.queued = WebSocketManager.MAX_QUEUE_BYTES
        assertEquals(WebSocketSendResult.BACKPRESSURE, f.manager.send("turn"))
        assertTrue(f.socket.sent.isEmpty())
        f.socket.queued = 0
        assertEquals(WebSocketSendResult.ACCEPTED, f.manager.send("turn"))
        f.fail(); runCurrent(); advanceTimeBy(2_000); runCurrent()
        f.socket.listener.onOpen()
        assertTrue(f.socket.sent.isEmpty())
    }

    @Test fun monitorFailurePreventsDialUntilRecovered() = runTest {
        val f = Fixture(this); f.start()
        f.manager.networkMonitorFailed(); f.manager.reconnect()
        assertEquals(WebSocketProblem.NETWORK_MONITOR, f.manager.state.value.problem)
        assertEquals(1, f.transport.sockets.size)
        f.manager.networkChanged("wifi")
        assertEquals(2, f.transport.sockets.size)
    }

    @Test fun noSubscriberAndOversizedAndBinaryMessagesAreDropped() = runTest {
        val f = Fixture(this); f.start(); f.socket.listener.onOpen()
        f.socket.listener.onText("no consumer")
        f.socket.listener.onText("x".repeat(70_000))
        f.socket.listener.onUnsupportedMessage()
        assertEquals(3L, f.manager.state.value.droppedMessages)
        assertEquals(2L, f.manager.state.value.receivedMessages)
        val received = mutableListOf<String>()
        backgroundScope.launch { f.manager.messages.collect { received += it.text } }
        runCurrent()
        f.socket.listener.onText("fresh"); runCurrent()
        assertEquals(listOf("fresh"), received)
    }

    @Test fun sendFailureLeavesConnectedStateAndRetries() = runTest {
        val f = Fixture(this); f.start(); f.socket.listener.onOpen(); f.socket.accept = false
        assertEquals(WebSocketSendResult.NOT_CONNECTED, f.manager.send("x"))
        assertEquals(WebSocketStatus.RETRY_WAIT, f.manager.state.value.status)
    }

    @Test fun queuedOldMessagesAreFilteredAfterReconnect() = runTest {
        val f = Fixture(this); f.start(); f.socket.listener.onOpen()
        val received = mutableListOf<String>()
        backgroundScope.launch { f.manager.messages.collect { received += it.text } }
        runCurrent()
        f.socket.listener.onText("old")
        f.manager.networkChanged("cell")
        f.socket.listener.onOpen()
        f.socket.listener.onText("new")
        runCurrent()
        assertEquals(listOf("new"), received)
    }

    @Test fun slowConsumerBufferIsBounded() = runTest {
        val f = Fixture(this); f.start(); f.socket.listener.onOpen()
        backgroundScope.launch { f.manager.messages.collect {} }
        runCurrent()
        repeat(100) { f.socket.listener.onText("event-$it") }
        assertEquals(68L, f.manager.state.value.droppedMessages)
    }

    @Test fun managerCanRestartAfterStop() = runTest {
        val f = Fixture(this); f.start(); f.manager.stop(); f.start()
        f.socket.listener.onOpen()
        assertEquals(2, f.transport.sockets.size)
        assertEquals(WebSocketStatus.CONNECTED, f.manager.state.value.status)
    }

    @Test fun sendCannotCrossConnectionGeneration() = runTest {
        val f = Fixture(this); f.start(); f.socket.listener.onOpen()
        val oldId = f.manager.state.value.connectionId
        f.manager.networkChanged("cell"); f.socket.listener.onOpen()
        assertEquals(WebSocketSendResult.NOT_CONNECTED, f.manager.send("old request", oldId))
        assertTrue(f.socket.sent.isEmpty())
    }

    @Test fun pastedUrlWhitespaceIsRemovedWithoutRewritingEncodedToken() {
        val pasted = " \twss://xiaoji.cainiuniu.win/\nws?token=abc\r\ndef\u00a0ghi\u3000&signature=a%20b+c%2Fd \n"
        val cleaned = WebSocketConfig.cleanUrlInput(pasted)
        assertEquals("wss://xiaoji.cainiuniu.win/ws?token=abcdefghi&signature=a%20b+c%2Fd", cleaned)
        assertNull(WebSocketConfig(cleaned).validationError())
        assertEquals(cleaned, WebSocketConfig.cleanUrlInput(cleaned))
        assertEquals("", WebSocketConfig.cleanUrlInput(" \t\r\n\u00a0"))
        assertNotNull(WebSocketConfig(WebSocketConfig.cleanUrlInput("wss://host/ws?token=abc\u200bdef")).validationError())
    }

    @Test fun allControlCharactersRejectedAsWhitespaceAreCleaned() {
        val expected = "wss://xiaoji.cainiuniu.win/ws?token=abcdef"
        ((0..31) + (127..159)).forEach { code ->
            val raw = "wss://xiaoji.cainiuniu.win/ws?token=abc${code.toChar()}def"
            assertNotNull(WebSocketConfig(raw).validationError())
            val cleaned = WebSocketConfig.cleanUrlInput(raw)
            assertEquals(expected, cleaned)
            assertNull(WebSocketConfig(cleaned).validationError())
        }
    }

    @Test fun inputDiagnosticsOnlyExposeInvisibleCharacterMetadata() {
        val input = "wss://private.example/ws?token=SECRET\u0085\u200b\n"
        val diagnostic = WebSocketConfig.inputDiagnostics(input)
        assertTrue(diagnostic.contains("unusual=3"))
        assertTrue(diagnostic.contains("U+0085"))
        assertTrue(diagnostic.contains("U+200B"))
        assertFalse(diagnostic.contains("SECRET"))
        assertFalse(diagnostic.contains("private"))
        assertTrue(WebSocketConfig.inputDiagnostics("\n".repeat(100)).length < 200)
    }

    @Test fun customDomainWithTokenIsAcceptedByValidatorAndTransportParser() {
        val token = "0123456789abcdef".repeat(4)
        val url = "wss://xiaoji.cainiuniu.win/ws?token=$token"
        assertNull(WebSocketConfig(url, enabled = true).validationError())
        val request = okhttp3.Request.Builder().url(url).build()
        assertEquals("xiaoji.cainiuniu.win", request.url.host)
        assertEquals("/ws", request.url.encodedPath)
        assertEquals(token, request.url.queryParameter("token"))
    }

    @Test fun malformedPasteExplainsProblemWithoutExposingToken() {
        val prefix = "wss://xiaoji.cainiuniu.win/ws?token="
        val cases = listOf(
            prefix + "private token" to "空格或换行",
            prefix + "private\ntoken" to "空格或换行",
            prefix + "private\u00a0token" to "空格或换行",
            prefix + "private\u200btoken" to "不可见字符",
            "`" + prefix + "private-token`" to "引号",
            "\"" + prefix + "private-token\"" to "引号",
            "wss：//xiaoji.cainiuniu.win/ws" to "半角",
            prefix + "private%token" to "非法字符",
        )
        cases.forEach { (url, hint) ->
            val error = WebSocketConfig(url).validationError().orEmpty()
            assertTrue(error, error.contains(hint))
            assertFalse(error.contains("private"))
        }
    }

    @Test fun configurationRejectsUnsafeAndMalformedUrls() {
        assertNotNull(WebSocketConfig("ws://host/ws").validationError())
        assertNull(WebSocketConfig("ws://192.168.1.2/ws", allowInsecure = true).validationError())
        assertNotNull(WebSocketConfig("wss://user:password@host/ws").validationError())
        assertNotNull(WebSocketConfig("wss://host/ws#token").validationError())
        assertNotNull(WebSocketConfig("wss://host:99999/ws").validationError())
        assertNull(WebSocketConfig("wss://host/ws?signature=secret").validationError())
        assertFalse(WebSocketConfig("wss://host/ws?signature=secret").toString().contains("secret"))
    }
}
