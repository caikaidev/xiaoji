package com.fuji.xiaoji.diagnostics

import android.content.Context
import android.provider.Settings
import com.fuji.foundation.Foundation
import com.fuji.foundation.log.LogUploadPoller
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.websocket.ServerEndpointSettings
import kotlinx.coroutines.CoroutineScope
import timber.log.Timber
import java.io.File

/** 生命周期由常驻服务管理，不依赖 WebSocket 是否连接。 */
internal class ServerLogUpload(context: Context, scope: CoroutineScope) {
    private val app = context.applicationContext
    private val equipCode = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
    // 轮询串行执行；每轮读取当前地址，本轮检查与上传复用同一个客户端。
    private var checkedClient: Pair<String, ServerLogClient>? = null
    private val poller = if (equipCode.isBlank()) null else LogUploadPoller(
        scope,
        checkUpload = {
            val url = ServerEndpointSettings.httpUrl(app)
            val client = checkedClient?.takeIf { it.first == url }?.second
                ?: ServerLogClient(url, equipCode, BuildConfig.VERSION_NAME).also { checkedClient = url to it }
            client.checkUpload()
        },
        snapshot = ::snapshot,
        upload = { file ->
            checkNotNull(checkedClient).second.upload(file)
            Timber.tag("HttpLog").i("日志快照上传成功：%d 字节", file.length())
        },
        onFailure = { error ->
            Timber.tag("HttpLog").w("日志检查或上传失败，五分钟后重试：%s", error.javaClass.simpleName)
        },
    )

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
