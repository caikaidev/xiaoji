package com.fuji.foundation.update

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.fuji.foundation.R
import timber.log.Timber
import java.io.File

/**
 * 通过系统 DownloadManager 下载 APK，完成后拉起安装（迁移自 DuShan ApkDownloadManager）。
 */
class ApkDownloadManager(context: Context) {

    private val context = context.applicationContext
    private var downloadId: Long = -1
    private var receiver: BroadcastReceiver? = null

    fun startDownload(url: String, title: String, description: String) {
        try {
            apkFile().takeIf { it.exists() }?.delete()
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(title)
                .setDescription(description)
                .setMimeType(APK_MIME)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, APK_FILE_NAME)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true)
            registerReceiver()
            downloadId = downloadManager().enqueue(request)
            Timber.i("APK download started: id=%d url=%s", downloadId, url)
            toast(context.getString(R.string.foundation_update_downloading))
        } catch (e: Exception) {
            Timber.e(e, "Failed to start APK download")
            toast(context.getString(R.string.foundation_update_download_failed, e.message))
        }
    }

    fun cleanup() {
        unregisterReceiver()
    }

    private fun registerReceiver() {
        unregisterReceiver()
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val id = intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) ?: -1
                if (id == downloadId) {
                    handleComplete()
                }
            }
        }
        // 广播由系统 DownloadManager 发出，需要 EXPORTED
        ContextCompat.registerReceiver(
            context,
            r,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )
        receiver = r
    }

    private fun unregisterReceiver() {
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
    }

    private fun handleComplete() {
        try {
            downloadManager().query(DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
                if (!cursor.moveToFirst()) {
                    Timber.w("Download record not found: %d", downloadId)
                    return
                }
                val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    install()
                } else {
                    val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    Timber.w("Download failed: status=%d reason=%d", status, reason)
                    toast(context.getString(R.string.foundation_update_download_failed_generic))
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "Error handling download completion")
        } finally {
            unregisterReceiver()
        }
    }

    private fun install() {
        val file = apkFile()
        if (!file.exists()) {
            toast(context.getString(R.string.foundation_update_apk_not_found))
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                Timber.w("Install unknown apps not allowed, opening settings")
                toast(context.getString(R.string.foundation_update_install_permission))
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                return
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.foundation.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, APK_MIME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            Timber.i("Installing APK: %s", file.absolutePath)
            context.startActivity(intent)
        } catch (e: Exception) {
            Timber.e(e, "Failed to install APK")
            toast(context.getString(R.string.foundation_update_install_failed, e.message))
        }
    }

    private fun apkFile() = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), APK_FILE_NAME)

    private fun downloadManager() = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    private fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val APK_FILE_NAME = "app_update.apk"
        const val APK_MIME = "application/vnd.android.package-archive"
    }
}
