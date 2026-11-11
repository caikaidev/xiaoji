package com.fuji.xiaoji.websocket

/** 仅描述报文形状，不记录正文、密文片段、密钥或设备凭据。 */
internal object WsDecodeDiagnostics {
    fun describe(wire: String): String {
        val trimmed = wire.trim()
        val firstNonHex = trimmed.indexOfFirst { Character.digit(it, 16) < 0 }
        val hex = trimmed.isNotEmpty() && firstNonHex == -1
        val even = trimmed.length % 2 == 0
        val format = when {
            trimmed.isEmpty() -> "EMPTY"
            trimmed.startsWith("{") -> "JSON_OBJECT"
            trimmed.startsWith("[") -> "JSON_ARRAY"
            trimmed.startsWith('"') -> "QUOTED"
            hex -> "HEX"
            else -> "OTHER"
        }
        return "chars=${wire.length} trimmedChars=${trimmed.length} format=$format hex=$hex " +
            "even=$even cipherBytes=${if (hex && even) trimmed.length / 2 else -1} " +
            "blockAligned=${hex && trimmed.length % 32 == 0} firstNonHex=$firstNonHex"
    }
}
