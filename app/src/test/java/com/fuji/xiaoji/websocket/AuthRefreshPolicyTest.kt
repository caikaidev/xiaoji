package com.fuji.xiaoji.websocket

import org.junit.Assert.*
import org.junit.Test

class AuthRefreshPolicyTest {
    @Test fun `连续失效限速到一分钟稳定后恢复首次间隔`() {
        val policy = AuthRefreshPolicy()
        assertEquals(listOf(5000L, 10000L, 20000L, 40000L, 60000L, 60000L), List(6) { policy.nextDelay() })
        policy.stable()
        assertEquals(5000L, policy.nextDelay())
    }
}
