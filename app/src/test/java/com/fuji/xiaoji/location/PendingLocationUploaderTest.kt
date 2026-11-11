package com.fuji.xiaoji.location

import org.junit.Assert.*
import org.junit.Test

class PendingLocationUploaderTest {
    private fun sample(id: Long) = PendingLocation(id, id * 1000, 29.0, 121.0, 0f)

    @Test fun `只删除成功记录并在失败点停止补传`() {
        val pending = mutableListOf(sample(1), sample(2), sample(3))
        val attempted = mutableListOf<Long>()
        val uploader = PendingLocationUploader(
            readPending = { limit -> pending.take(limit) },
            acknowledge = { id -> pending.removeAll { it.id == id } },
            upload = { attempted.add(it.id); it.id != 2L },
        )
        uploader.flush()
        assertEquals(listOf(1L, 2L), attempted)
        assertEquals(listOf(2L, 3L), pending.map { it.id })

        val recovered = PendingLocationUploader({ pending.take(it) },
            { id -> pending.removeAll { it.id == id } }, { true })
        recovered.flush()
        assertTrue(pending.isEmpty())
    }

    @Test fun `每轮有数量上限且服务停止后不继续上传`() {
        val pending = (1L..30L).map(::sample).toMutableList()
        var active = true
        val uploader = PendingLocationUploader({ pending.take(it) },
            { id -> pending.removeAll { it.id == id } }, { true })
        uploader.flush()
        assertEquals(10, pending.size)

        val stopping = PendingLocationUploader({ pending.take(it) },
            { id -> pending.removeAll { it.id == id } }, { active = false; true })
        stopping.flush { active }
        assertEquals(9, pending.size)
    }
}
