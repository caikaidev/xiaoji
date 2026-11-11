package com.fuji.xiaoji.websocket

import org.junit.Assert.*
import org.junit.Test

class WsDecodeDiagnosticsTest {
    @Test fun `定位明文 JSON 但不输出报文内容`() {
        val wire = """ {"token":"private-token","content":"私人内容"} """
        val summary = WsDecodeDiagnostics.describe(wire)
        assertTrue(summary.contains("format=JSON_OBJECT"))
        assertTrue(summary.contains("hex=false"))
        assertTrue(summary.contains("firstNonHex=0"))
        assertFalse(summary.contains("private-token"))
        assertFalse(summary.contains("私人内容"))
    }
    @Test fun `区分奇数长度与 SM4 分组不对齐`() {
        assertTrue(WsDecodeDiagnostics.describe("abc").contains("even=false"))
        assertTrue(WsDecodeDiagnostics.describe("abcd").contains("blockAligned=false"))
        assertTrue(WsDecodeDiagnostics.describe("ab".repeat(16)).contains("blockAligned=true"))
        assertTrue(WsDecodeDiagnostics.describe("").contains("format=EMPTY"))
        assertTrue(WsDecodeDiagnostics.describe("\"aabb\"").contains("format=QUOTED"))
    }
}
