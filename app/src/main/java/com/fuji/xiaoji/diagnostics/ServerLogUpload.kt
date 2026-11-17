package com.fuji.xiaoji.diagnostics

import android.content.Context
import android.provider.Settings
import com.fuji.foundation.Foundation
import com.fuji.foundation.log.LogUploadPoller
import com.fuji.xiaoji.BuildConfig
import kotlinx.coroutines.CoroutineScope
import timber.log.Timber
import java.io.File

/** 生命周期由常驻服务管理，不依赖 WebSocket 是否连接。 */
internal class ServerLogUpload(context: Context, scope: CoroutineScope) {
    private val app = context.applicationContext
    private val equipCode = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
    private val client = equipCode.takeIf { it.isNotBlank() }?.let {
        ServerLogClient(com.fuji.xiaoji.websocket.ServerEndpointSettings.httpUrl(app), it, BuildConfig.VERSION_NAME)
    }
    private val poller = client?.let { http ->
        LogUploadPoller(scope, http::checkUpload, ::snapshot, { file ->
            http.upload(file)
            Timber.tag("HttpLog").i("日志快照上传成功：%d 字节", file.length())
        }, { error ->
            Timber.tag("HttpLog").w("日志检查或上传失败，五分钟后重试：%s", error.javaClass.simpleName)
        })
    }

    fun start() {
        if (poller == null) Timber.tag("HttpLog").w("设备编号为空，暂停日志上传检查")
        poller?.start()
    }

    fun stop() {
        poller?.stop()
    }

    private fun snapshot(): File? {
        val captured = Foundation.fileLogger?.captureSnapshot() ?: return null
        return captured.use {
            val directory = File(app.cacheDir, "server-log-upload").apply { mkdirs() }
            val file = File.createTempFile("xiaoji-logs-", ".zip", directory)
            captured.writeZip(file)
        }
    }
}
