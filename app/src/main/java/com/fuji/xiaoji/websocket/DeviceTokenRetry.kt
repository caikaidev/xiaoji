package com.fuji.xiaoji.websocket

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** 每轮最多请求设备令牌十次；成功或取消立即结束，耗尽后由用户手动发起新一轮。 */
internal suspend fun retryDeviceToken(
    onFailure: (Exception, Int, Boolean) -> Unit,
    request: suspend (Int) -> Unit,
) {
    for (attempt in 1..10) {
        currentCoroutineContext().ensureActive()
        try {
            request(attempt)
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val retry = attempt < 10
            onFailure(error, attempt, retry)
            if (retry) delay(5_000)
        }
    }
}
