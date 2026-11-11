package com.fuji.xiaoji.websocket

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.json.JSONObject

/** 每次连接独立运行，由连接代次的协程取消负责停止；与协议 Ping 并存。 */
internal class BusinessHeartbeat(
    private val equipCode: String,
    private val version: String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun run(send: (String) -> Boolean) {
        while (currentCoroutineContext().isActive) {
            val packet = JSONObject().put("code", 0).put("msg", "success")
                .put("data", JSONObject().put("type", "app").put("cmdType", "keep_alived")
                    .put("equipCode", equipCode).put("version", version).put("timestamp", now()))
            if (!send(packet.toString())) return
            delay(30_000)
        }
    }
}
