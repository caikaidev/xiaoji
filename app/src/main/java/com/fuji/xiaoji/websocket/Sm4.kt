package com.fuji.xiaoji.websocket

import java.nio.charset.StandardCharsets

/**
 * SM4/ECB/PKCS7Padding 加解密，与服务端 Sm4Fast.java（BouncyCastle）语义完全一致：
 * key 为 32 位 hex 字符串（16 字节），明文按 UTF-8 编码，密文输出小写 hex 字符串。
 *
 * 纯 Kotlin 实现（GB/T 32907-2016），不引入 BouncyCastle 依赖。
 * 正确性由 test-vectors/vectors.json 的向量保证，见配套单测 Sm4Test。
 */
object Sm4 {

    private val SBOX = intArrayOf(
        214, 144, 233, 254, 204, 225, 61, 183,
        22, 182, 20, 194, 40, 251, 44, 5,
        43, 103, 154, 118, 42, 190, 4, 195,
        170, 68, 19, 38, 73, 134, 6, 153,
        156, 66, 80, 244, 145, 239, 152, 122,
        51, 84, 11, 67, 237, 207, 172, 98,
        228, 179, 28, 169, 201, 8, 232, 149,
        128, 223, 148, 250, 117, 143, 63, 166,
        71, 7, 167, 252, 243, 115, 23, 186,
        131, 89, 60, 25, 230, 133, 79, 168,
        104, 107, 129, 178, 113, 100, 218, 139,
        248, 235, 15, 75, 112, 86, 157, 53,
        30, 36, 14, 94, 99, 88, 209, 162,
        37, 34, 124, 59, 1, 33, 120, 135,
        212, 0, 70, 87, 159, 211, 39, 82,
        76, 54, 2, 231, 160, 196, 200, 158,
        234, 191, 138, 210, 64, 199, 56, 181,
        163, 247, 242, 206, 249, 97, 21, 161,
        224, 174, 93, 164, 155, 52, 26, 85,
        173, 147, 50, 48, 245, 140, 177, 227,
        29, 246, 226, 46, 130, 102, 202, 96,
        192, 41, 35, 171, 13, 83, 78, 111,
        213, 219, 55, 69, 222, 253, 142, 47,
        3, 255, 106, 114, 109, 108, 91, 81,
        141, 27, 175, 146, 187, 221, 188, 127,
        17, 217, 92, 65, 31, 16, 90, 216,
        10, 193, 49, 136, 165, 205, 123, 189,
        45, 116, 208, 18, 184, 229, 180, 176,
        137, 105, 151, 74, 12, 150, 119, 126,
        101, 185, 241, 9, 197, 110, 198, 132,
        24, 240, 125, 236, 58, 220, 77, 32,
        121, 238, 95, 62, 215, 203, 57, 72
    )

    private val FK = intArrayOf(
        0xa3b1bac6.toInt(), 0x56aa3350, 0x677d9197, 0xb27022dc.toInt()
    )

    private val CK = intArrayOf(
        0x00070e15, 0x1c232a31, 0x383f464d, 0x545b6269,
        0x70777e85, 0x8c939aa1.toInt(), 0xa8afb6bd.toInt(), 0xc4cbd2d9.toInt(),
        0xe0e7eef5.toInt(), 0xfc030a11.toInt(), 0x181f262d, 0x343b4249,
        0x50575e65, 0x6c737a81, 0x888f969d.toInt(), 0xa4abb2b9.toInt(),
        0xc0c7ced5.toInt(), 0xdce3eaf1.toInt(), 0xf8ff060d.toInt(), 0x141b2229,
        0x30373e45, 0x4c535a61, 0x686f767d, 0x848b9299.toInt(),
        0xa0a7aeb5.toInt(), 0xbcc3cad1.toInt(), 0xd8dfe6ed.toInt(), 0xf4fb0209.toInt(),
        0x10171e25, 0x2c333a41, 0x484f565d, 0x646b7279
    )

    fun encryptEcbHex(hexKey: String, plainText: String): String {
        val data = plainText.toByteArray(StandardCharsets.UTF_8)
        val pad = 16 - data.size % 16
        val padded = ByteArray(data.size + pad)
        System.arraycopy(data, 0, padded, 0, data.size)
        for (i in data.size until padded.size) padded[i] = pad.toByte()
        val rk = roundKeys(keyBytes(hexKey), decrypt = false)
        val out = ByteArray(padded.size)
        var offset = 0
        while (offset < padded.size) {
            cryptBlock(padded, offset, rk, out, offset)
            offset += 16
        }
        return toHex(out)
    }

    fun decryptEcbHex(hexKey: String, cipherHex: String): String {
        val data = fromHex(cipherHex.trim())
        require(data.isNotEmpty() && data.size % 16 == 0) { "SM4 ciphertext length invalid" }
        val rk = roundKeys(keyBytes(hexKey), decrypt = true)
        val out = ByteArray(data.size)
        var offset = 0
        while (offset < data.size) {
            cryptBlock(data, offset, rk, out, offset)
            offset += 16
        }
        val pad = out[out.size - 1].toInt()
        require(pad in 1..16) { "SM4 bad PKCS7 padding" }
        for (i in out.size - pad until out.size) {
            require(out[i].toInt() == pad) { "SM4 bad PKCS7 padding" }
        }
        return String(out, 0, out.size - pad, StandardCharsets.UTF_8)
    }

    private fun keyBytes(hexKey: String): ByteArray {
        val key = fromHex(hexKey)
        require(key.size == 16) { "SM4 key must be 16 bytes (32 hex chars)" }
        return key
    }

    private fun roundKeys(key: ByteArray, decrypt: Boolean): IntArray {
        val k = IntArray(36)
        for (i in 0 until 4) {
            val w = (key[i * 4].toInt() and 0xff shl 24) or
                (key[i * 4 + 1].toInt() and 0xff shl 16) or
                (key[i * 4 + 2].toInt() and 0xff shl 8) or
                (key[i * 4 + 3].toInt() and 0xff)
            k[i] = w xor FK[i]
        }
        val rk = IntArray(32)
        for (i in 0 until 32) {
            k[i + 4] = k[i] xor linP(tau(k[i + 1] xor k[i + 2] xor k[i + 3] xor CK[i]))
            rk[i] = k[i + 4]
        }
        if (decrypt) rk.reverse()
        return rk
    }

    private fun cryptBlock(input: ByteArray, offset: Int, rk: IntArray, out: ByteArray, outOffset: Int) {
        val x = IntArray(36)
        for (i in 0 until 4) {
            x[i] = (input[offset + i * 4].toInt() and 0xff shl 24) or
                (input[offset + i * 4 + 1].toInt() and 0xff shl 16) or
                (input[offset + i * 4 + 2].toInt() and 0xff shl 8) or
                (input[offset + i * 4 + 3].toInt() and 0xff)
        }
        for (i in 0 until 32) {
            x[i + 4] = x[i] xor lin(tau(x[i + 1] xor x[i + 2] xor x[i + 3] xor rk[i]))
        }
        for (i in 0 until 4) {
            val w = x[35 - i]
            out[outOffset + i * 4] = (w ushr 24).toByte()
            out[outOffset + i * 4 + 1] = (w ushr 16).toByte()
            out[outOffset + i * 4 + 2] = (w ushr 8).toByte()
            out[outOffset + i * 4 + 3] = w.toByte()
        }
    }

    private fun tau(a: Int): Int =
        (SBOX[a ushr 24 and 0xff] shl 24) or
            (SBOX[a ushr 16 and 0xff] shl 16) or
            (SBOX[a ushr 8 and 0xff] shl 8) or
            SBOX[a and 0xff]

    private fun lin(b: Int): Int = b xor b.rotateLeft(2) xor b.rotateLeft(10) xor b.rotateLeft(18) xor b.rotateLeft(24)

    private fun linP(b: Int): Int = b xor b.rotateLeft(13) xor b.rotateLeft(23)

    private fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(Character.forDigit(v ushr 4, 16))
            sb.append(Character.forDigit(v and 0x0f, 16))
        }
        return sb.toString()
    }

    private fun fromHex(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "hex string length must be even" }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "invalid hex string" }
            out[i] = (hi shl 4 or lo).toByte()
        }
        return out
    }
}
