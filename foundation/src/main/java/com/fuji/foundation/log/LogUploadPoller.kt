package com.fuji.foundation.log

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** 按需上传的串行轮询；快照回调必须返回独立临时文件，由本类在结束后删除。 */
class LogUploadPoller(
    private val scope: CoroutineScope,
    private val checkUpload: suspend () -> Boolean,
    private val snapshot: () -> File?,
    private val upload: suspend (File) -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private var job: Job? = null
    // 取消不会立即中断阻塞 I/O，重启时须等待旧任务清理完毕。
    private val mutex = Mutex()

    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(dispatcher) {
            mutex.withLock {
                while (currentCoroutineContext().isActive) {
                    try {
                        if (checkUpload()) {
                            currentCoroutineContext().ensureActive()
                            val file = snapshot()
                            if (file != null) {
                                try {
                                    currentCoroutineContext().ensureActive()
                                    upload(file)
                                } finally {
                                    file.delete()
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        onFailure(e)
                    }
                    delay(INTERVAL_MILLIS)
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    companion object {
        const val INTERVAL_MILLIS = 5 * 60 * 1000L
    }
}
