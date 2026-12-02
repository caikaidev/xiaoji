package com.fuji.xiaoji.diagnostics

import android.content.Context
import android.provider.Settings
import com.fuji.foundation.Foundation
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.camera.CameraPreviewEvidence
import com.fuji.xiaoji.websocket.ServerEndpointSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import timber.log.Timber
import java.io.File

/** 手动上传不等待服务端轮询开关；退出设置会取消请求，临时文件始终清理。 */
internal object ManualLogUpload {
    private val mutex = Mutex()
    suspend fun upload(context: Context, includeCameraEvidence: Boolean = false): Int = withContext(Dispatchers.IO) {
        check(mutex.tryLock()) { "已有日志正在上传" }
        var file: File? = null
        try {
            val app = context.applicationContext
            val code = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
            val client = ServerLogClient(ServerEndpointSettings.httpUrl(app), code, BuildConfig.VERSION_NAME)
            Timber.tag("HttpLog").i("用户发起手动日志上传")
            val snapshot = checkNotNull(Foundation.fileLogger?.captureSnapshot()) { "日志尚未初始化" }
            snapshot.use {
                val dir = File(app.cacheDir, "server-log-upload").apply { mkdirs() }
                val target = File.createTempFile("manual-logs-", ".zip", dir)
                file = target
                var images = 0
                it.writeZip(target) { zip ->
                    if (includeCameraEvidence) images = CameraPreviewEvidence.appendToZip(app, zip)
                }
                client.upload(target)
                Timber.tag("HttpLog").i("手动日志上传成功：%d 字节，摄像头快照 %d 张", target.length(), images)
                images
            }
        } catch (e: Exception) {
            Timber.tag("HttpLog").w("手动日志上传未完成：%s", e.javaClass.simpleName)
            throw e
        } finally {
            file?.delete()
            mutex.unlock()
        }
    }
}
