package com.fuji.xiaoji.websocket

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** 以有上限的间隔持续重试，成功或取消时结束。 */
internal suspend fun retryDeviceToken(
    onFailure: (Exception, Int, Long) -> Unit,
    request: suspend (Int) -> Unit,
) {
    var attempt = 1
    var waitMillis = 5_000L
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            request(attempt)
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onFailure(error, attempt, waitMillis)
            delay(waitMillis)
            waitMillis = (waitMillis * 2).coerceAtMost(60_000L)
            if (attempt < Int.MAX_VALUE) attempt++
        }
    }
}
