package com.fuji.xiaoji.location

/** 单线程按顺序补传；服务端确认前保留记录，失败后停止本轮以避免持续请求。 */
internal class PendingLocationUploader(
    private val readPending: (Int) -> List<PendingLocation>,
    private val acknowledge: (Long) -> Unit,
    private val upload: (PendingLocation) -> Boolean,
) {
    fun flush(shouldContinue: () -> Boolean = { true }) {
        for (sample in readPending(20)) {
            if (!shouldContinue() || !upload(sample)) break
            acknowledge(sample.id)
        }
    }
}
