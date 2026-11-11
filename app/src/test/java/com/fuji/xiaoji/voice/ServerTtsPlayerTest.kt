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
}
