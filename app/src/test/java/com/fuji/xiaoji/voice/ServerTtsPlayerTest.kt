package com.fuji.xiaoji.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ServerTtsPlayerTest {
    @Test fun `播报依次执行且合成失败不会阻断后续消息`() {
        val played = LinkedBlockingQueue<String>()
        val finished = LinkedBlockingQueue<String>()
        val player = ServerTtsPlayer(
            synthesize = { if (it == "失败") error("测试失败") else it.toByteArray() },
            play = { played.offer(String(it)); Unit },
            report = { id, outcome, _ -> if (outcome == "播放完成" || outcome.startsWith("播报失败")) finished.offer("$id:$outcome") },
        )
        try {
            assertTrue(player.enqueue(1, "第一句"))
            assertTrue(player.enqueue(2, "失败"))
            assertTrue(player.enqueue(3, "第三句"))
            assertEquals("第一句", played.poll(5, TimeUnit.SECONDS))
            assertEquals("第三句", played.poll(5, TimeUnit.SECONDS))
            assertEquals("1:播放完成", finished.poll(5, TimeUnit.SECONDS))
            assertTrue(finished.poll(5, TimeUnit.SECONDS).startsWith("2:播报失败"))
            assertEquals("3:播放完成", finished.poll(5, TimeUnit.SECONDS))
        } finally { player.stop() }
    }

    @Test fun `停止服务后迟到的合成结果不得播放`() = runBlocking {
        val began = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val played = LinkedBlockingQueue<Boolean>()
        val player = ServerTtsPlayer(
            synthesize = { began.complete(Unit); CompletableDeferred<ByteArray>().await() },
            play = { played.offer(true); Unit },
            report = { _, outcome, _ -> if (outcome == "播放已取消") cancelled.complete(Unit) },
        )
        assertTrue(player.enqueue(1, "测试"))
        withTimeout(5_000) { began.await() }
        player.stop()
        withTimeout(5_000) { cancelled.await() }
        assertFalse(player.enqueue(2, "新消息"))
        assertTrue(played.isEmpty())
    }
    @Test fun `过期播报不播放且不会阻塞下一条有效指令`() {
        val played = LinkedBlockingQueue<String>()
        val outcomes = LinkedBlockingQueue<String>()
        val player = ServerTtsPlayer(
            synthesize = { it.toByteArray() },
            play = { played.offer(String(it)); Unit },
            report = { _, outcome, _ -> if (outcome.startsWith("播报失败") || outcome == "播放完成") outcomes.offer(outcome) },
        )
        try {
            player.enqueue(1, "旧指令") { false }
            player.enqueue(2, "新指令")
            assertTrue(outcomes.poll(5, TimeUnit.SECONDS).startsWith("播报失败"))
            assertEquals("播放完成", outcomes.poll(5, TimeUnit.SECONDS))
            assertEquals("新指令", played.poll(5, TimeUnit.SECONDS))
            assertTrue(played.isEmpty())
        } finally { player.stop() }
    }

    @Test fun `播放等待超时释放占用后仍能处理下一条`() {
        val outcomes = LinkedBlockingQueue<String>()
        var count = 0
        val player = ServerTtsPlayer(
            synthesize = { it.toByteArray() }, play = {},
            report = { _, outcome, _ -> if (outcome.startsWith("播报失败") || outcome == "播放完成") outcomes.offer(outcome) },
            withPlayback = { block ->
                if (count++ == 0) withTimeout(1) { kotlinx.coroutines.delay(100) } else block()
            },
        )
        try {
            player.enqueue(1, "超时")
            player.enqueue(2, "继续")
            assertTrue(outcomes.poll(5, TimeUnit.SECONDS).startsWith("播报失败"))
            assertEquals("播放完成", outcomes.poll(5, TimeUnit.SECONDS))
        } finally { player.stop() }
    }

    @Test fun `流式首播即报告播放且排空前不报告完成`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val drain = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val player = ServerTtsPlayer(
            synthesize = { error("不得等待整段合成") }, play = { error("不得走静态播放") },
            streamAndPlay = { _, onStarted -> onStarted(); drain.await() },
            report = { _, outcome, _ ->
                if (outcome == "正在播放") started.complete(Unit)
                if (outcome == "播放完成") done.complete(Unit)
            },
        )
        try {
            player.enqueue(1, "测试")
            withTimeout(5000) { started.await() }
            assertFalse(done.isCompleted)
            drain.complete(Unit)
            withTimeout(5000) { done.await() }
        } finally { player.stop() }
    }

    @Test fun `流式中途失败后仍可播放下一条`() {
        val results = LinkedBlockingQueue<String>()
        val player = ServerTtsPlayer(
            synthesize = { error("不得走整段合成") }, play = {},
            streamAndPlay = { text, onStarted -> onStarted(); if (text == "失败") error("断流") },
            report = { id, outcome, _ ->
                if (outcome.startsWith("播报失败") || outcome == "播放完成") results.offer("$id:$outcome")
            },
        )
        try {
            player.enqueue(1, "失败")
            player.enqueue(2, "恢复")
            assertTrue(results.poll(5, TimeUnit.SECONDS).startsWith("1:播报失败"))
            assertEquals("2:播放完成", results.poll(5, TimeUnit.SECONDS))
        } finally { player.stop() }
    }

    @Test fun `停止服务取消正在进行的流式会话`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val player = ServerTtsPlayer(
            synthesize = { byteArrayOf() }, play = {}, report = { _, _, _ -> },
            streamAndPlay = { _, _ ->
                try { started.complete(Unit); CompletableDeferred<Unit>().await() }
                finally { released.complete(Unit) }
            },
        )
        player.enqueue(1, "测试")
        withTimeout(5000) { started.await() }
        player.stop()
        withTimeout(5000) { released.await() }
        assertFalse(player.enqueue(2, "不再接受"))
    }
}
