package com.fuji.xiaoji.websocket

import com.fuji.xiaoji.assistant.Command
import com.fuji.xiaoji.camera.CameraMode
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceServerProtocolTest {
    private fun decode(result: JSONObject) = VoiceServerProtocol.response(JSONObject().put("version", 1)
        .put("type", "voice.response").put("requestId", "id").put("result", result).toString(), "id")
    private fun command(action: String, target: String = "") = JSONObject().put("action", action).put("target", target)

    @Test fun supportedCommandsStayWithinNativeWhitelist() {
        val app = decode(command("launch_app", "微信")) as VoiceServerProtocol.Decision.Builtin
        assertTrue(app.command is Command.LaunchApp)
        val unknown = decode(command("open_web", "https://evil.example")) as VoiceServerProtocol.Decision.Builtin
        assertTrue(unknown.command is Command.Reply)
        val call = decode(command("call", "张三").put("number", "+86 13800138000")) as VoiceServerProtocol.Decision.Builtin
        assertEquals("+8613800138000", (call.command as Command.Call).number)
    }

    @Test fun cameraModesAreValidated() {
        assertEquals(CameraMode.CH2, (decode(command("camera.open").put("mode", "ch2")) as VoiceServerProtocol.Decision.Camera).mode)
        assertNull((decode(command("camera.close")) as VoiceServerProtocol.Decision.Camera).mode)
        assertTrue(runCatching { decode(command("camera.open").put("mode", "right")) }.isFailure)
    }

    @Test fun unknownActionsInvalidPhoneAndWrongFieldTypesFail() {
        for (obj in listOf(command("shell"), command("call").put("number", "*123#"),
            command("reply").put("say", 123), command("reply").put("say", "x".repeat(1001)),
            command("reply"))) {
            assertTrue(runCatching { decode(obj) }.exceptionOrNull() is VoiceServerException)
        }
    }

    @Test fun versionErrorsAndServerErrorsNeverExecute() {
        val error = """{"version":1,"type":"voice.response","requestId":"id","error":{"code":"BUSY","message":"private"}}"""
        assertEquals("服务器暂时无法处理，请稍后重试", runCatching {
            VoiceServerProtocol.response(error, "id")
        }.exceptionOrNull()?.message)
        assertTrue(runCatching { VoiceServerProtocol.response(error.replace("\"version\":1", "\"version\":2"), "id") }.isFailure)
        assertNull(VoiceServerProtocol.response("not json", "id"))
        assertNull(VoiceServerProtocol.response(error, "another"))
    }

    @Test fun textIsEncodedAsDataAndInputIsBounded() {
        val text = "\"\\\n你好"
        assertEquals(text, JSONObject(VoiceServerProtocol.request("id", text, 1)).getJSONObject("payload").getString("text"))
        assertTrue(runCatching { VoiceServerProtocol.request("id", "", 1) }.isFailure)
        assertTrue(runCatching { VoiceServerProtocol.request("id", "x".repeat(4001), 1) }.isFailure)
    }
}
