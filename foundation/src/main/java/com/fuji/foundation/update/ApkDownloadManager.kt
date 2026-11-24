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
import androidx.core.content.pm.PackageInfoCompat
import com.fuji.foundation.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * 通过系统 DownloadManager 下载 APK，完成后拉起安装（迁移自 DuShan ApkDownloadManager）。
 */
class ApkDownloadManager(context: Context) {

    private val context = context.applicationContext
    private val preferences = this.context.getSharedPreferences("foundation_update", Context.MODE_PRIVATE)
    private val pendingInstall = PendingApkInstall(
        { preferences.getString("pending_install", "").orEmpty() },
        { preferences.edit().putString("pending_install", it).apply() },
    )

    /** 只在安装权限授权返回后自动续装；安装页取消后由用户点击重试。 */
    fun resumeAfterPermission(): Boolean {
        val file = pendingApkFile() ?: return false
        if (!pendingInstall.resumeAfterPermission(context.packageManager.canRequestPackageInstalls())) return false
        install(file)
        return true
    }

    private val downloadId: Long
        get() = preferences.getLong(KEY_DOWNLOAD_ID, -1)
    private val tracker = ApkDownloadTracker(
        readId = { downloadId },
        writeId = { preferences.edit().putLong(KEY_DOWNLOAD_ID, it).apply() },
        isActive = { id -> readDownload(id)?.isActive == true },
    )
    private var receiver: BroadcastReceiver? = null
    private var progress = ApkDownloadProgress(ApkDownloadPhase.IDLE)

    internal val activeUrl: String?
        get() = if (downloadId >= 0L) preferences.getString(KEY_APK_URL, null) else null

    internal suspend fun progressFor(url: String): ApkDownloadProgress {
        val id = downloadId
        if (preferences.getString(KEY_APK_URL, null) != url) {
            return ApkDownloadProgress(if (id >= 0L) ApkDownloadPhase.OTHER_DOWNLOAD else ApkDownloadPhase.IDLE)
        }
        if (id >= 0L) {
            try {
                val snapshot = withContext(Dispatchers.IO) { readDownload(id) }
                applyDownloadSnapshot(id, snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.d(e, "无法读取 APK 下载进度")
            }
            if (preferences.getString(KEY_APK_URL, null) != url) {
                return ApkDownloadProgress(if (downloadId >= 0L) ApkDownloadPhase.OTHER_DOWNLOAD else ApkDownloadPhase.IDLE)
            }
        } else if (progress.phase == ApkDownloadPhase.IDLE && pendingApkFile() != null) {
            progress = ApkDownloadProgress(
                if (pendingInstall.isWaitingForPermission) ApkDownloadPhase.WAITING_PERMISSION else ApkDownloadPhase.READY,
            )
        }
        return progress
    }

    init {
        if (downloadId >= 0) {
            // 先注册再查询，覆盖进程恢复时下载恰好完成、广播已发出的情况。
            registerReceiver()
            handleComplete()
        }
    }

    fun isDownloading(): Boolean = try {
        tracker.isDownloading()
    } catch (e: Exception) {
        Timber.w(e, "无法查询 APK 下载状态，暂不重复下载")
        true
    }

    fun startDownload(url: String, title: String, description: String) {
        if (downloadId >= 0L) {
            // 让已跟踪的任务先处理终态，避免进度查询与重试同时拉起安装。
            handleComplete()
            return
        }
        if (preferences.getString(KEY_APK_URL, null) == url) {
            pendingApkFile()?.let {
                install(it)
                return
            }
        }
        try {
            pendingInstall.clear()
            preferences.edit().putString(KEY_APK_URL, url)
                .putLong(KEY_DOWNLOAD_STARTED_FOR, installedPackageInfo().lastUpdateTime)
                .apply()
            apkFile().takeIf { it.exists() }?.delete()
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(title)
                .setDescription(description)
                .setMimeType(APK_MIME)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, APK_FILE_NAME)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true)
            progress = ApkDownloadProgress(ApkDownloadPhase.QUEUED)
            registerReceiver()
            tracker.started(downloadManager().enqueue(request))
            Timber.i("APK download started: id=%d url=%s", downloadId, url)
            toast(context.getString(R.string.foundation_update_downloading))
            handleComplete()
        } catch (e: Exception) {
            unregisterReceiver()
            progress = ApkDownloadProgress(ApkDownloadPhase.FAILED)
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
        val id = downloadId
        if (id < 0L) return
        try {
            applyDownloadSnapshot(id, readDownload(id))
        } catch (e: Exception) {
            Timber.e(e, "Error handling download completion")
        }
    }

    private fun readDownload(id: Long): DownloadSnapshot? {
        val cursor = downloadManager().query(DownloadManager.Query().setFilterById(id))
            ?: throw IOException("无法查询下载任务")
        return cursor.use {
            if (!it.moveToFirst()) return@use null
            DownloadSnapshot(
                status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                bytesDownloaded = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                totalBytes = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                reason = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)),
            )
        }
    }

    private fun applyDownloadSnapshot(id: Long, snapshot: DownloadSnapshot?) {
        // 下载广播可能先于前台异步查询返回，过期结果不得再次安装或覆盖重试状态。
        if (id != downloadId) return
        if (snapshot?.isActive == true) {
            val phase = when (snapshot.status) {
                DownloadManager.STATUS_RUNNING -> ApkDownloadPhase.DOWNLOADING
                DownloadManager.STATUS_PAUSED -> ApkDownloadPhase.PAUSED
                else -> ApkDownloadPhase.QUEUED
            }
            progress = ApkDownloadProgress(phase, snapshot.bytesDownloaded, snapshot.totalBytes)
            return
        }

        val succeeded = snapshot?.status == DownloadManager.STATUS_SUCCESSFUL
        // 先保留待安装记录，再清除下载任务号，进程恢复时仍能继续安装。
        if (succeeded) pendingInstall.downloaded()
        tracker.finished(id)
        unregisterReceiver()
        progress = ApkDownloadProgress(ApkDownloadPhase.FAILED)
        if (succeeded) {
            val file = pendingApkFile()
            if (file != null) {
                install(file)
                return
            }
        }
        Timber.w("Download failed: id=%d status=%s reason=%s", id, snapshot?.status, snapshot?.reason)
        toast(context.getString(R.string.foundation_update_download_failed_generic))
    }

    private data class DownloadSnapshot(
        val status: Int,
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val reason: Int,
    ) {
        val isActive: Boolean
            get() = status == DownloadManager.STATUS_PENDING || status == DownloadManager.STATUS_RUNNING ||
                status == DownloadManager.STATUS_PAUSED
    }

    private fun pendingApkFile(): File? {
        if (!pendingInstall.pending) return null
        val file = apkFile()
        val startedForInstalledAt = preferences.getLong(KEY_DOWNLOAD_STARTED_FOR, -1L).takeIf { it >= 0L }
        return file.takeIf {
            pendingInstall.canReuse(startedForInstalledAt, installedPackageInfo().lastUpdateTime, file.lastModified())
        }
    }

    private fun installedPackageInfo() = context.packageManager.getPackageInfo(context.packageName, 0)

    private fun reportInvalidApk(@androidx.annotation.StringRes message: Int) {
        pendingInstall.clear()
        progress = ApkDownloadProgress(ApkDownloadPhase.FAILED, failureMessage = message)
        toast(context.getString(message))
    }

    private fun install(file: File) {
        if (!file.exists()) {
            reportInvalidApk(R.string.foundation_update_apk_not_found)
            return
        }
        try {
            val archive = context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            if (archive == null || archive.packageName != context.packageName) {
                // 文件损坏或错误包名必须允许同地址重新下载；权限拒绝和安装取消则保留文件。
                file.delete()
                reportInvalidApk(R.string.foundation_update_apk_invalid)
                return
            }
            if (PackageInfoCompat.getLongVersionCode(archive) <
                PackageInfoCompat.getLongVersionCode(installedPackageInfo())) {
                reportInvalidApk(R.string.foundation_update_apk_older)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                Timber.w("Install unknown apps not allowed, opening settings")
                toast(context.getString(R.string.foundation_update_install_permission))
                pendingInstall.waitingForPermission()
                progress = ApkDownloadProgress(ApkDownloadPhase.WAITING_PERMISSION)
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
            progress = ApkDownloadProgress(ApkDownloadPhase.READY)
        } catch (e: Exception) {
            progress = ApkDownloadProgress(ApkDownloadPhase.INSTALL_FAILED)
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
        const val KEY_DOWNLOAD_ID = "apk_download_id"
        const val KEY_APK_URL = "apk_url"
        const val KEY_DOWNLOAD_STARTED_FOR = "apk_download_started_for_install_time"
        const val APK_FILE_NAME = "app_update.apk"
        const val APK_MIME = "application/vnd.android.package-archive"
    }
}
