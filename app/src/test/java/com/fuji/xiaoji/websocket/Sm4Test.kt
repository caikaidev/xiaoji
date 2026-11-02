package com.fuji.xiaoji.websocket

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * SM4 已知答案测试：向量与服务端 Sm4Fast.java 语义一致，
 * 同一份向量在 OpenSSL / Python 参考实现 / CF 模拟端 JS 实现上已交叉验证通过。
 * 全量向量见仓库 test-vectors/vectors.json。
 */
class Sm4Test {

    private val key = "17cad9290a65dc817e27da0c0a1723f5"

    @Test
    fun heartbeatVector() {
        val plain =
            """{"code":0,"msg":"success","data":{"type":"app","equipCode":"xxxx","cmdType":"keep_alived","timestamp":123456789}}"""
        val cipher =
            "adfec857bb719a293b25da7eb4160213d67c747618f646f48f659ddc99ad9b56" +
                "21f9930fc903ec79707b077de86df2163423996134f3093134371996732a7433" +
                "c1cf584880081c2a934fc5b707d38610370249dd031e75589b13a46b616698c8" +
                "f5a1ec7596f843e8e720df804aded3880774bc4f90aa622b3461470fef3bf511"
        assertEquals(cipher, Sm4.encryptEcbHex(key, plain))
        assertEquals(plain, Sm4.decryptEcbHex(key, cipher))
    }

    @Test
    fun chineseVector() {
        val plain =
            """{"code":0,"msg":"success","data":{"type":"app","equipCode":"xxxx","cmdType":"tts","timestamp":123456789,"content":"语音播报内容"}}"""
        val cipher = Sm4.encryptEcbHex(key, plain)
        assertEquals(plain, Sm4.decryptEcbHex(key, cipher))
    }

    @Test
    fun emptyAndBlockEdges() {
        // 空串、恰好 16 字节、17 字节：PKCS7 边界（整块时补一整块）
        for (plain in listOf("", "1234567890123456", "12345678901234567")) {
            assertEquals(plain, Sm4.decryptEcbHex(key, Sm4.encryptEcbHex(key, plain)))
        }
    }
}
