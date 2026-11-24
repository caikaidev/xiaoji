package com.fuji.xiaoji.websocket

import com.fuji.xiaoji.BuildConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody

/** HTTP 固定明文 JSON；WS 显式选择 SM4 或明文，解密失败禁止自动降级。 */
internal class ServerPacketCodec(private val mode: String, private val key: String) {
    private fun validate() {
        require(mode in setOf("json", "sm4")) { "业务协议模式无效" }
        require(mode != "sm4" || hasSm4Key(key)) { "SM4 密钥未配置或格式错误" }
    }
    fun encode(plain: String): String {
        validate()
        return if (mode == "sm4") Sm4.encryptEcbHex(key, plain) else plain
    }
    fun decode(wire: String): String {
        validate()
        require(wire.length <= MAX_WIRE_CHARS) { "业务响应过大" }
        return if (mode == "sm4") Sm4.decryptEcbHex(key, wire.trim()) else wire
    }
    fun body(plain: String): RequestBody = encode(plain).toRequestBody(
        (if (mode == "sm4") "text/plain; charset=utf-8" else "application/json; charset=utf-8").toMediaType())

    fun read(body: ResponseBody?): String {
        val source = requireNotNull(body) { "业务响应为空" }.source()
        source.request(MAX_WIRE_CHARS + 1L)
        require(source.buffer.size <= MAX_WIRE_CHARS) { "业务响应过大" }
        return decode(source.readUtf8())
    }
    companion object {
        const val MAX_WIRE_CHARS = 131_072
        private val SM4_KEY_PATTERN = Regex("[0-9a-fA-F]{32}")

        fun hasSm4Key(key: String = BuildConfig.SM4_KEY): Boolean = SM4_KEY_PATTERN.matches(key)

        fun http() = ServerPacketCodec("json", "")
        fun webSocket(key: String = BuildConfig.SM4_KEY, encrypted: Boolean = false) =
            ServerPacketCodec(if (encrypted) "sm4" else "json", key)
    }
}
