package com.fuji.foundation.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

internal class KeepAliveWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        KeepAlive.restoreIfNeeded(applicationContext, KeepAlive.SOURCE_WORKER)
        return Result.success()
    }
}
