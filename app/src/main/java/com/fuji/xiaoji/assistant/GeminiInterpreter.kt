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

    /** 实际使用的模型：配置的模型下线（404）时自动换成接口列表里最新的 Flash 模型。 */
    @Volatile var model: String = config.geminiModel
        private set

    override fun interpret(text: String): Command {
        val started = System.currentTimeMillis()
        val output = try {
            generate(model, text)
        } catch (e: ModelNotFoundException) {
            val fallback = latestFlashModel()?.takeIf { it != model } ?: throw e.toIOException()
            Timber.w("Gemini model %s not found, switch to %s", model, fallback)
            model = fallback
            generate(fallback, text)
        }
        Timber.i("Gemini %s %dms: %s -> %s", model, System.currentTimeMillis() - started, text, output)
        return Command.parse(output, catalog)
    }

    private fun generate(model: String, text: String): String {
        val request = Request.Builder()
            .url("${baseUrl()}/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", config.geminiApiKey)
            .post(requestBody(CommandPrompt.system(catalog), text).toString().toRequestBody(JSON))
            .build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                Timber.w("Gemini HTTP %d (%s): %s", response.code, model, body.take(500))
                if (response.code == 404) throw ModelNotFoundException(errorMessage(body))
                throw IOException("大模型请求失败（HTTP ${response.code}）${errorMessage(body)?.let { "：$it" }.orEmpty()}")
            }
            return outputText(body)
        }
    }

    /** 查模型列表，取最新的 Flash 模型；查不到返回 null。 */
    private fun latestFlashModel(): String? {
        val request = Request.Builder()
            .url("${baseUrl()}/v1beta/models?pageSize=1000")
            .header("x-goog-api-key", config.geminiApiKey)
            .build()
        return runCatching {
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    Timber.w("Gemini list models HTTP %d: %s", response.code, body.take(500))
                    null
                } else {
                    pickFlashModel(body)
                }
            }
        }.onFailure { Timber.w(it, "Gemini list models failed") }.getOrNull()
    }

    private fun baseUrl() = config.geminiBaseUrl.trimEnd('/')

    private class ModelNotFoundException(val detail: String?) : IOException(detail) {
        fun toIOException() = IOException("大模型请求失败（HTTP 404）${detail?.let { "：$it" }.orEmpty()}")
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

        /**
         * 从 `models.list` 的返回里挑最新的稳定版 Flash 模型（支持 generateContent，排除 lite / 预览 / 图片 / 语音等变体），
         * 按版本号取最大的，如 `models/gemini-3.8-flash` → `gemini-3.8-flash`。
         */
        fun pickFlashModel(body: String): String? {
            val models = JSONObject(body).optJSONArray("models") ?: return null
            val excluded = listOf("lite", "preview", "exp", "image", "tts", "audio", "live", "thinking", "latest")
            return (0 until models.length())
                .mapNotNull { models.optJSONObject(it) }
                .filter { model ->
                    val methods = model.optJSONArray("supportedGenerationMethods")
                    methods != null && (0 until methods.length()).any { methods.optString(it) == "generateContent" }
                }
                .map { it.optString("name").removePrefix("models/") }
                .filter { name -> name.startsWith("gemini-") && name.contains("flash") && excluded.none { name.contains(it) } }
                .maxByOrNull { versionOf(it) }
        }

        /** `gemini-3.8-flash` → 3008，`gemini-3.10-flash` → 3010；没有版本号的排最后。 */
        private fun versionOf(name: String): Int {
            val match = Regex("""gemini-(\d+)(?:\.(\d+))?""").find(name) ?: return 0
            val major = match.groupValues[1].toIntOrNull() ?: 0
            val minor = match.groupValues[2].toIntOrNull() ?: 0
            return major * 1000 + minor
        }

        /** 接口错误返回里的 `error.message`，方便直接在浮层看到原因。 */
        fun errorMessage(body: String): String? =
            runCatching { JSONObject(body).optJSONObject("error")?.optString("message") }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.take(120)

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
