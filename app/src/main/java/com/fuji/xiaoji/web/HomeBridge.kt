package com.fuji.xiaoji.web

import android.webkit.JavascriptInterface
import com.fuji.xiaoji.web.bridge.BridgeSession

/** 只提供 JSON 消息入口；业务能力由固定方法注册表决定。回调必须由宿主转到主线程。 */
class HomeBridge(private val receive: (String) -> Unit, private val legacyOpenSettings: () -> Unit) {
    @JavascriptInterface
    fun postMessage(message: String) {
        if (message.length <= BridgeSession.MAX_MESSAGE_CHARS) receive(message)
    }

    /** 兼容最初的 Mock；新 H5 使用 XiaojiBridge.call("settings.open")。 */
    @JavascriptInterface
    fun openSettings() = legacyOpenSettings()

    companion object { const val NAME = "XiaojiNative" }
}
