package com.fuji.xiaoji.web

import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.fuji.xiaoji.SettingsActivity

/** 两个 WebView 容器共用的页面跳转入口，返回 true 表示已消费链接。 */
object NativePageNavigator {
    fun handle(context: Context, url: String, isMainFrame: Boolean): Boolean {
        when (val result = NativePageRoute.resolve(url, isMainFrame)) {
            NativePageRoute.Result.NotNative -> return false
            NativePageRoute.Result.Unsupported -> {
                if (isMainFrame) Toast.makeText(context, "暂不支持此页面链接", Toast.LENGTH_SHORT).show()
            }
            is NativePageRoute.Result.Open -> {
                val target = when (result.destination) {
                    NativePageRoute.Destination.SETTINGS -> SettingsActivity::class.java
                }
                context.startActivity(Intent(context, target).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
        }
        return true
    }
}
