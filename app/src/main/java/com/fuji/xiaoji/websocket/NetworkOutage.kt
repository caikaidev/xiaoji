package com.fuji.xiaoji.websocket

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest

/** 连接恢复会取消计时，重试过程中的各个状态共用同一个计时窗口。 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<Boolean>.prolongedOutage(): Flow<Boolean> =
    distinctUntilChanged().transformLatest { disconnected ->
        emit(false)
        if (disconnected) {
            delay(5 * 60_000L)
            emit(true)
        }
    }
