package com.fuji.xiaoji.voice

import org.json.JSONObject
import java.util.Base64

/** 超拟人合成协议；固定输出与现有播放器一致的 16k、16bit、单声道 PCM。 */
internal object SmartTtsProtocol {
    const val HOST = "cbm01.cn-huabei-1.xf-yun.com"
    const val PATH = "/v1/private/mcd9m97e6"

    fun request(appId: String, voice: String, text: String): JSONObject = JSONObject()
        .put("header", JSONObject().put("app_id", appId).put("status", 2))
        .put("parameter", JSONObject()
            // 禁止额外改写播报正文；x5/x6 发音人不使用口语化参数。
            .put("oral", JSONObject().put("spark_assist", 0).put("remain", 1))
            .put("tts", JSONObject().put("vcn", voice).put("speed", 50)
                .put("volume", 80).put("pitch", 50).put("bgs", 0).put("reg", 0).put("rdn", 0)
                .put("audio", JSONObject().put("encoding", "raw").put("sample_rate", 16000)
                    .put("channels", 1).put("bit_depth", 16).put("frame_size", 0))))
        .put("payload", JSONObject().put("text", JSONObject()
            .put("encoding", "utf8").put("compress", "raw").put("format", "plain")
            .put("status", 2).put("seq", 0)
            .put("text", Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8)))))

    data class Frame(val code: Int, val message: String, val audio: ByteArray, val finished: Boolean)

    fun response(text: String): Frame {
        val json = JSONObject(text)
        val header = json.getJSONObject("header")
        val code = header.getInt("code")
        if (code != 0) return Frame(code, header.optString("message"), byteArrayOf(), false)
        val audio = json.optJSONObject("payload")?.optJSONObject("audio")
        if (audio != null) {
            require(audio.optString("encoding", "raw") == "raw" &&
                audio.optInt("sample_rate", 16000) == 16000 &&
                audio.optInt("channels", 1) == 1 && audio.optInt("bit_depth", 16) == 16) {
                "合成音频格式与播放器不匹配"
            }
        }
        return Frame(0, "", Base64.getDecoder().decode(audio?.optString("audio").orEmpty()),
            header.optInt("status", -1) == 2)
    }
}
