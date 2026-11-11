package com.fuji.foundation.log

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class LogUploadPollerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `立即检查并每五分钟轮询且重复启动不会重复检查`() = runTest {
        var checks = 0
        val poller = LogUploadPoller(backgroundScope, { checks++; false },
            { error("不应生成快照") }, { error("不应上传") }, { throw it }, StandardTestDispatcher(testScheduler))
        poller.start(); poller.start(); runCurrent()
        assertEquals(1, checks)
        advanceTimeBy(299_999); runCurrent(); assertEquals(1, checks)
        advanceTimeBy(1); runCurrent(); assertEquals(2, checks)
        poller.stop()
        advanceTimeBy(600_000); runCurrent(); assertEquals(2, checks)
    }

    @Test fun `需要上传时使用快照并在成功后仅删除快照`() = runTest {
        val source = temporary.newFile("today.log").apply { writeText("原始日志") }
        val snapshot = temporary.newFile("snapshot.zip").apply { writeText("固定内容") }
        var uploads = 0
        val poller = LogUploadPoller(backgroundScope, { true }, { snapshot }, {
            source.appendText("继续写入")
            assertEquals("固定内容", it.readText())
            uploads++
        }, { throw it }, StandardTestDispatcher(testScheduler))
        poller.start(); runCurrent(); poller.stop()
        assertEquals(1, uploads)
        assertFalse(snapshot.exists())
        assertEquals("原始日志继续写入", source.readText())
    }

    @Test fun `上传失败清理快照并等五分钟后重新检查`() = runTest {
        var checks = 0
        var failures = 0
        val snapshot = temporary.newFile("snapshot.zip")
        val poller = LogUploadPoller(backgroundScope, { ++checks == 1 }, { snapshot },
            { throw IOException("网络失败") }, { failures++ }, StandardTestDispatcher(testScheduler))
        poller.start(); runCurrent()
        assertFalse(snapshot.exists()); assertEquals(1, failures)
        advanceTimeBy(299_999); runCurrent(); assertEquals(1, checks)
        advanceTimeBy(1); runCurrent(); assertEquals(2, checks)
        poller.stop()
    }

    @Test fun `检查失败下一轮仍可继续且不生成快照`() = runTest {
        var checks = 0
        var failures = 0
        val poller = LogUploadPoller(backgroundScope, { checks++; throw IOException() },
            { error("不应生成快照") }, {}, { failures++ }, StandardTestDispatcher(testScheduler))
        poller.start(); runCurrent()
        advanceTimeBy(300_000); runCurrent(); poller.stop()
        assertEquals(2, checks); assertEquals(2, failures)
    }

    @Test fun `停止发生在检查中时不继续生成快照且可重新启动`() = runTest {
        var checks = 0
        lateinit var poller: LogUploadPoller
        poller = LogUploadPoller(backgroundScope, { checks++; poller.stop(); true },
            { error("不应生成快照") }, {}, { throw it }, StandardTestDispatcher(testScheduler))
        poller.start(); runCurrent()
        poller.start(); runCurrent()
        assertEquals(2, checks)
    }

    @Test fun `取消上传不记录为失败且仍清理快照`() = runTest {
        val snapshot = temporary.newFile("snapshot.zip")
        val poller = LogUploadPoller(backgroundScope, { true }, { snapshot },
            { throw CancellationException() }, { error("不应记录失败") }, StandardTestDispatcher(testScheduler))
        poller.start(); runCurrent()
        advanceTimeBy(600_000); runCurrent()
        assertFalse(snapshot.exists())
    }

    @Test fun `停止后重启须等待旧的阻塞请求退出避免并行上传`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val oldEntered = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val newEntered = CountDownLatch(1)
        val checks = AtomicInteger()
        val poller = LogUploadPoller(scope, {
            if (checks.incrementAndGet() == 1) {
                oldEntered.countDown()
                check(releaseOld.await(5, TimeUnit.SECONDS))
            } else newEntered.countDown()
            false
        }, { error("不应生成快照") }, {}, { throw it })
        try {
            poller.start()
            assertTrue(oldEntered.await(5, TimeUnit.SECONDS))
            poller.stop(); poller.start()
            assertFalse(newEntered.await(100, TimeUnit.MILLISECONDS))
            releaseOld.countDown()
            assertTrue(newEntered.await(5, TimeUnit.SECONDS))
        } finally {
            releaseOld.countDown()
            poller.stop()
            scope.cancel()
        }
    }

    @Test fun `停止发生在快照生成中时清理文件且不发起上传`() = runTest {
        val snapshot = temporary.newFile("snapshot.zip")
        lateinit var poller: LogUploadPoller
        poller = LogUploadPoller(backgroundScope, { true }, { poller.stop(); snapshot },
            { error("不应上传") }, { throw it }, StandardTestDispatcher(testScheduler))
        poller.start(); runCurrent()
        assertFalse(snapshot.exists())
    }

    @Test fun `没有可用日志时跳过上传并继续下一轮`() = runTest {
        var checks = 0
        val poller = LogUploadPoller(backgroundScope, { checks++; true }, { null },
            { error("不应上传") }, { throw it }, StandardTestDispatcher(testScheduler))
        poller.start(); runCurrent()
        advanceTimeBy(300_000); runCurrent(); poller.stop()
        assertEquals(2, checks)
    }

    @Test fun `等待网络响应时停止任务也会清理快照`() = runTest {
        val snapshot = temporary.newFile("snapshot.zip")
        val poller = LogUploadPoller(backgroundScope, { true }, { snapshot },
            { awaitCancellation() }, { error("不应记录失败") }, StandardTestDispatcher(testScheduler))
        poller.start(); runCurrent()
        assertTrue(snapshot.exists())
        poller.stop(); runCurrent()
        assertFalse(snapshot.exists())
    }
}
