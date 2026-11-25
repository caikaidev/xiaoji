package com.fuji.xiaoji.update

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

internal class UpdateAnnouncer(
    private val scope: CoroutineScope,
    private val play: suspend (String) -> Unit,
) {
    private val announcing = AtomicBoolean(false)

    fun announce() {
        if (!announcing.compareAndSet(false, true)) {
            Timber.tag("UpdateTts").d("丢弃重复的升级语音提示")
            return
        }
        scope.launch {
            try {
                play("请先升级APP程序")
                Timber.tag("UpdateTts").i("升级语音提示播放完成")
            } catch (error: TimeoutCancellationException) {
                Timber.tag("UpdateTts").w(error, "升级语音提示超时")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.tag("UpdateTts").w(error, "升级语音提示失败")
            }
        }.invokeOnCompletion { announcing.set(false) }
    }
}
