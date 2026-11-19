package com.fuji.xiaoji.websocket

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** 成功或取消立即结束；启动默认最多十次，切回前台可只发起一次。 */
internal suspend fun retryDeviceToken(
    maxAttempts: Int = 10,
    onFailure: (Exception, Int, Boolean) -> Unit,
    request: suspend (Int) -> Unit,
) {
    for (attempt in 1..maxAttempts) {
        currentCoroutineContext().ensureActive()
        try {
            request(attempt)
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val retry = attempt < maxAttempts
            onFailure(error, attempt, retry)
            if (retry) delay(5_000)
        }
    }
}
