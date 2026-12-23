package com.fuji.xiaoji.update

import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.websocket.ServerPacketCodec
import com.fuji.foundation.update.UpdateInfo
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 业务升级接口；阻塞请求由 foundation 的更新检查器在 IO 线程调用。 */
internal class ServerVersionClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .callTimeout(15, TimeUnit.SECONDS).build(),
    private val codec: ServerPacketCodec = ServerPacketCodec.http(),
    private val clientType: String = BuildConfig.CLIENT_TYPE,
) {
    fun check(
        url: String,
        equipCode: String,
        version: String,
        versionCode: Long,
        clientType: String = this.clientType,
    ): UpdateInfo? {
        require(equipCode.isNotBlank()) { "设备编号为空" }
        val body = JSONObject().put("type", "app").put("equipCode", equipCode)
            .put("timestamp", System.currentTimeMillis()).put("version", version)
            .put("versionCode", versionCode)
        if (clientType.isNotBlank()) body.put("client_type", clientType)
        val request = Request.Builder().url(url).header("Cache-Control", "no-cache")
            .post(codec.body(body.toString())).build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("升级接口 HTTP ${response.code}")
            try {
                val result = JSONObject(codec.read(response.body))
                val code = result.opt("code") as? Number
                if (code?.toDouble() != 0.0) throw IOException("升级接口业务状态未成功")
                if (!result.has("data")) throw IOException("升级接口缺少 data")
                if (result.isNull("data")) return@use null
                val data = result.getJSONObject("data")
                UpdateInfo(
                    versionCode = data.optionalLong("versionCode"),
                    versionName = data.optionalString("versionName"),
                    content = data.optionalString("content"),
                    minSupport = data.optionalLong("minSupport"),
                    url = data.optionalString("url"),
                    deviceList = deviceList(data),
                )
            } catch (e: JSONException) {
                throw IOException("升级接口响应格式错误", e)
            }
        }
    }

    private fun JSONObject.optionalLong(key: String): Long? =
        if (isNull(key)) null else getLong(key)

    private fun JSONObject.optionalString(key: String): String? =
        if (isNull(key)) null else getString(key)

    private fun deviceList(data: JSONObject): List<String>? {
        if (data.isNull("deviceList")) return null
        val entries = data.getJSONArray("deviceList").strings()
        // 兼容接口示例：["[\"设备一\"", "\"设备二\"]"]；拼回数组后再严格解析。
        return if (entries.firstOrNull()?.trim()?.startsWith("[") == true) {
            JSONArray(entries.joinToString(",")).strings()
        } else entries
    }

    private fun JSONArray.strings(): List<String> = (0 until length()).map { index ->
        opt(index) as? String ?: throw JSONException("白名单设备号必须是字符串")
    }
}
