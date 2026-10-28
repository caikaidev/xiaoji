package com.fuji.xiaoji.diagnostics

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.fuji.foundation.log.DiagnosticArchive
import com.fuji.xiaoji.BuildConfig
import com.fuji.xiaoji.websocket.ServerWebSocket
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 测试专用上传入口；不读取可编辑的 WS 地址作为上传目标，不自动重试 POST。 */
object LogUploadUi {
    private val busy = AtomicBoolean(false)
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(120, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS).build()

    fun show(activity: AppCompatActivity, collect: () -> Map<String, String>) {
        if (!BuildConfig.LOG_UPLOAD_ENABLED) return
        val url = BuildConfig.LOG_UPLOAD_URL.toHttpUrlOrNull()
        if (url == null || !url.isHttps || url.encodedPath != "/logs/upload" ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null ||
            !BuildConfig.LOG_UPLOAD_TOKEN.matches(Regex("[a-fA-F0-9]{64}"))) {
            Toast.makeText(activity, "上传未配置，请检查打包时的上传地址和 Token", Toast.LENGTH_LONG).show()
            return
        }
        MaterialAlertDialogBuilder(activity).setTitle("上传测试日志")
            .setMessage("将上传文本诊断日志到 ${url.host}，不包含摄像头图片或录音。日志可能包含业务内容，由维护人员手动删除。是否上传？")
            .setNegativeButton("取消", null)
            .setPositiveButton("上传") { _, _ ->
                if (!busy.compareAndSet(false, true)) {
                    Toast.makeText(activity, "已有日志正在上传", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val context = activity.applicationContext
                // 凭据只用于本地脱敏，不写入报告。
                val wsUrl = ServerWebSocket.configuration(context).url
                val wsToken = runCatching { android.net.Uri.parse(wsUrl).getQueryParameter("token") }.getOrNull().orEmpty()
                val secrets = listOf(BuildConfig.LOG_UPLOAD_TOKEN, BuildConfig.IFLYTEK_API_KEY,
                    BuildConfig.IFLYTEK_API_SECRET, wsToken)
                Toast.makeText(activity, "正在整理并上传日志…", Toast.LENGTH_LONG).show()
                activity.lifecycleScope.launch {
                    try {
                        val id = withContext(Dispatchers.IO) {
                            val file = File(context.cacheDir, "log-upload-${UUID.randomUUID()}.zip")
                            try {
                                val entries = collect() + ("build.txt" to "version=${BuildConfig.VERSION_NAME}\nbuild=${BuildConfig.BUILD_ID}\ncommit=${BuildConfig.BUILD_COMMIT}\ntime=${BuildConfig.BUILD_TIME}")
                                DiagnosticArchive.write(file, entries, secrets)
                                val request = Request.Builder().url(url)
                                    .header("Authorization", "Bearer ${BuildConfig.LOG_UPLOAD_TOKEN}")
                                    .post(file.asRequestBody("application/zip".toMediaType())).build()
                                client.newCall(request).execute().use { response ->
                                    if (response.code != 201) throw UploadFailure(when (response.code) {
                                        401 -> "上传凭据无效，请联系维护人员"
                                        413 -> "日志超过大小限制，请使用本地导出"
                                        429 -> "上传过于频繁或达到当日额度，请稍后再试"
                                        503 -> "上传服务尚未启用或配置不完整"
                                        else -> "上传失败（HTTP ${response.code}），可使用本地导出"
                                    })
                                    val source = response.body?.source() ?: throw UploadFailure("服务器未返回报告编号")
                                    source.request(4097)
                                    if (source.buffer.size > 4096) throw UploadFailure("服务器响应异常")
                                    val reportId = JSONObject(source.readUtf8()).optString("reportId")
                                    if (!reportId.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))) throw UploadFailure("服务器报告编号无效")
                                    reportId
                                }
                            } finally { file.delete() }
                        }
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            MaterialAlertDialogBuilder(activity).setTitle("上传成功")
                                .setMessage("报告编号：\n$id\n\n请将编号发给维护人员。")
                                .setPositiveButton("复制编号") { _, _ ->
                                    (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                                        .setPrimaryClip(ClipData.newPlainText("日志报告编号", id))
                                }.setNegativeButton("关闭", null).show()
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        if (!activity.isFinishing) Toast.makeText(activity,
                            (e as? UploadFailure)?.message ?: "上传未完成，请检查网络；若已传到服务器，重复上传会生成新报告。也可使用本地导出。",
                            Toast.LENGTH_LONG).show()
                    } finally { busy.set(false) }
                }
            }.show()
    }

    fun textTail(file: File): String = RandomAccessFile(file, "r").use { input ->
        val start = (input.length() - 2 * 1024 * 1024).coerceAtLeast(0)
        input.seek(start)
        if (start > 0) input.readLine()
        val bytes = ByteArray((input.length() - input.filePointer).coerceIn(0, 2L * 1024 * 1024).toInt())
        input.readFully(bytes)
        bytes.toString(Charsets.UTF_8)
    }
    private class UploadFailure(message: String) : Exception(message)
}
