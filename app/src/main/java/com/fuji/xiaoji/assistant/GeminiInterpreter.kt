package com.fuji.xiaoji.assistant

import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * 直连 Gemini `generateContent` 接口，系统提示词见 [CommandPrompt]，用 responseSchema 约束只输出指令 JSON。
 * 国内网络访问不了 Google 时，把 [AssistantConfig.geminiBaseUrl] 换成可用的中转地址（路径格式相同）。
 */
class GeminiInterpreter(
    private val http: OkHttpClient,
    private val config: AssistantConfig,
    private val catalog: CommandCatalog,
) : CommandInterpreter {

    override fun interpret(text: String): Command {
        val url = "${config.geminiBaseUrl.trimEnd('/')}/v1beta/models/${config.geminiModel}:generateContent"
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", config.geminiApiKey)
            .post(requestBody(CommandPrompt.system(catalog), text).toString().toRequestBody(JSON))
            .build()
        val started = System.currentTimeMillis()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                Timber.w("Gemini HTTP %d: %s", response.code, body.take(500))
                throw IOException("大模型请求失败（HTTP ${response.code}）")
            }
            val output = outputText(body)
            Timber.i("Gemini %dms: %s -> %s", System.currentTimeMillis() - started, text, output)
            return Command.parse(output, catalog)
        }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        fun requestBody(systemPrompt: String, text: String): JSONObject = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", text)))
                ),
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0)
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", responseSchema()),
            )

        private fun responseSchema(): JSONObject {
            val string = { JSONObject().put("type", "STRING") }
            val actions = JSONArray(
                listOf(Command.ACTION_CALL, Command.ACTION_OPEN_WEB, Command.ACTION_LAUNCH_APP, Command.ACTION_REPLY)
            )
            return JSONObject()
                .put("type", "OBJECT")
                .put(
                    "properties",
                    JSONObject()
                        .put("action", JSONObject().put("type", "STRING").put("enum", actions))
                        .put("target", string())
                        .put("number", string())
                        .put("say", string()),
                )
                .put("required", JSONArray(listOf("action", "say")))
        }

        /** 取 `candidates[0].content.parts[*].text` 拼起来；被安全策略拦截等没有内容时抛异常。 */
        fun outputText(body: String): String {
            val root = JSONObject(body)
            val parts = root.optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts")
                ?: throw IOException("大模型没有返回内容")
            return (0 until parts.length()).joinToString("") { parts.optJSONObject(it)?.optString("text").orEmpty() }
        }
    }
}
