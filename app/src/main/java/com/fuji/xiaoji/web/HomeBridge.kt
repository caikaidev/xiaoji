package com.fuji.xiaoji.web

import android.webkit.JavascriptInterface

/** 只允许打开固定的原生设置页，不接收 Intent、文件路径或任意操作参数。 */
class HomeBridge(private val open: () -> Unit) {
    @JavascriptInterface
    fun openSettings() = open()

    companion object {
        const val NAME = "XiaojiNative"
    }
}
