package com.fuji.xiaoji.assistant

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

class GeminiInterpreterTest {

    @Test
    fun requestBody_hasPromptTextAndSchema() {
        val body = GeminiInterpreter.requestBody("系统提示", "打开高德")
        assertEquals("系统提示", body.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text"))
        val content = body.getJSONArray("contents").getJSONObject(0)
        assertEquals("user", content.getString("role"))
        assertEquals("打开高德", content.getJSONArray("parts").getJSONObject(0).getString("text"))
        val generation = body.getJSONObject("generationConfig")
        assertEquals("application/json", generation.getString("responseMimeType"))
        val actions = generation.getJSONObject("responseSchema").getJSONObject("properties")
            .getJSONObject("action").getJSONArray("enum")
        assertEquals(4, actions.length())
    }

    @Test
    fun outputText_joinsParts() {
        val body = """{"candidates":[{"content":{"role":"model","parts":[{"text":"{\"action\":"},{"text":"\"reply\",\"say\":\"好\"}"}]}}]}"""
        assertEquals("""{"action":"reply","say":"好"}""", GeminiInterpreter.outputText(body))
    }

    @Test(expected = IOException::class)
    fun outputText_blockedResponse_throws() {
        GeminiInterpreter.outputText("""{"promptFeedback":{"blockReason":"SAFETY"}}""")
    }
}
