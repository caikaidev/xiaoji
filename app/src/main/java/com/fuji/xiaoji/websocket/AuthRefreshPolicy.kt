package com.fuji.xiaoji.websocket

/** 反复收到鉴权拒绝时退避；只有连接稳定一分钟才重置，防止频繁请求设备令牌。 */
internal class AuthRefreshPolicy {
    private var failures = 0
    fun nextDelay(): Long = (5_000L shl failures++.coerceAtMost(4)).coerceAtMost(60_000L)
    fun stable() { failures = 0 }
}
