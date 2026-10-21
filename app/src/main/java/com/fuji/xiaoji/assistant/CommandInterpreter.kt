package com.fuji.xiaoji.assistant

/**
 * 把一句话解析成指令。现在由 [GeminiInterpreter] 直连 Gemini，以后换成服务端 WebSocket 时只换实现。
 * 在工作线程调用，可以阻塞；失败时抛异常，由调用方转成提示语。
 */
fun interface CommandInterpreter {
    fun interpret(text: String): Command
}
