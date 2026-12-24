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
import com.fuji.foundation.Foundation
import com.fuji.foundation.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * 通过系统 DownloadManager 下载 APK，完成后拉起安装（迁移自 DuShan ApkDownloadManager）。
 */
class ApkDownloadManager(context: Context) {

    private val context = context.applicationContext
    private val preferences = this.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val pendingInstall = PendingApkInstall(
        { preferences.getString(KEY_PENDING_INSTALL, "").orEmpty() },
        { preferences.edit().putString(KEY_PENDING_INSTALL, it).apply() },
    )

    /** 只在安装权限授权返回后自动续装；手动重试会重新下载。 */
    fun resumeAfterPermission(): Boolean {
        if (Foundation.updateConfig?.silentInstall == true) return false
        val file = pendingApkFile() ?: return false
        if (!pendingInstall.resumeAfterPermission(context.packageManager.canRequestPackageInstalls())) return false
        install(file)
        return true
    }

    private val downloadId: Long
        get() = preferences.getLong(KEY_DOWNLOAD_ID, -1)
    private val tracker = ApkDownloadTracker(
        readId = { downloadId },
        writeId = { id ->
            val edit = preferences.edit().putLong(KEY_DOWNLOAD_ID, id)
            if (Foundation.updateConfig?.automaticDownload == true) edit.commit() else edit.apply()
        },
        isActive = { id ->
            downloadManager().query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                cursor.moveToFirst() && cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) in
                    setOf(DownloadManager.STATUS_PENDING, DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED)
            } ?: false
        },
    )
    private var receiver: BroadcastReceiver? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var validationJob: Job? = null

    internal data class ReadyUpdate(val versionCode: Long, val versionName: String)
    private val automatic: Boolean get() = Foundation.updateConfig?.automaticDownload == true
    internal val isVerifying: Boolean get() = validationJob?.isActive == true
    internal val downloadFailed: Boolean get() = automatic && preferences.getBoolean(KEY_AUTO_FAILED, false)

    /** 已校验的 APK 在进程重建或点击稍后后仍保留，覆盖安装后不再复用。 */
    internal fun readyUpdate(): ReadyUpdate? {
        if (!automatic || isInstalling()) return null
        val target = preferences.getLong(KEY_READY_VERSION, -1L)
        if (target < 0) return null
        val file = apkFile()
        val installed = installedPackageInfo()
        if (!AutomaticUpdatePolicy.isNewer(PackageInfoCompat.getLongVersionCode(installed), target)) {
            clearReady()
            return null
        }
        if (!file.isFile || file.length() != preferences.getLong(KEY_READY_SIZE, -1L) ||
            file.lastModified() != preferences.getLong(KEY_READY_MODIFIED, -1L) ||
            installed.lastUpdateTime != preferences.getLong(KEY_DOWNLOAD_STARTED_FOR, -1L)) {
            failAutomaticDownload(-1L, "已下载 APK 丢失或发生变化")
            return null
        }
        return ReadyUpdate(target, preferences.getString(KEY_READY_NAME, null) ?: target.toString())
    }

    internal fun readyPromptDue(): Boolean = AutomaticUpdatePolicy.promptDue(
        preferences.getLong(KEY_READY_PROMPT_AFTER, 0L), System.currentTimeMillis(),
    )

    internal fun deferReadyPrompt(target: Long): Boolean {
        if (preferences.getLong(KEY_READY_VERSION, -1L) != target) return false
        return preferences.edit().putLong(KEY_READY_PROMPT_AFTER,
            System.currentTimeMillis() + AutomaticUpdatePolicy.RETRY_INTERVAL_MS).commit()
    }

    /** 唯一的自动下载后安装入口，必须来自用户确认。 */
    internal fun installReadyUpdate(target: Long): Boolean {
        if (isInstalling() || readyUpdate()?.versionCode != target) return false
        if (!deferReadyPrompt(target)) return false
        Timber.i("AutoUpdate user_confirmed target=%d", target)
        SilentApkInstaller.install(context, apkFile(), target)
        return true
    }

    private fun clearReady() {
        preferences.edit().remove(KEY_READY_VERSION).remove(KEY_READY_NAME).remove(KEY_READY_SIZE)
            .remove(KEY_READY_MODIFIED).remove(KEY_READY_PROMPT_AFTER).commit()
    }

    private fun failAutomaticDownload(id: Long, reason: String) {
        Timber.w("AutoUpdate download_failed id=%d target=%d reason=%s", id,
            preferences.getLong(KEY_DOWNLOAD_TARGET, -1L), reason)
        if (id >= 0L) {
            try {
                downloadManager().remove(id)
            } catch (error: Exception) {
                // 系统取消失败时保留任务号，避免孤儿下载仍写入同一路径时启动第二个任务。
                Timber.w(error, "AutoUpdate remove_failed id=%d; keep tracked", id)
                preferences.edit().putLong(KEY_DOWNLOAD_ID, id).putBoolean(KEY_AUTO_FAILED, true).commit()
                return
            }
        }
        pendingInstall.clear()
        clearReady()
        runCatching { if (apkFile().exists() && !apkFile().delete()) Timber.w("AutoUpdate partial_cleanup_failed") }
        preferences.edit().putLong(KEY_DOWNLOAD_ID, -1L).putBoolean(KEY_AUTO_FAILED, true)
            .putLong(KEY_AUTO_ATTEMPT_AT, System.currentTimeMillis()).commit()
        unregisterReceiver()
    }

    private fun verifyAutomaticDownload(id: Long) {
        if (isVerifying) return
        val target = preferences.getLong(KEY_DOWNLOAD_TARGET, -1L)
        if (target < 0L) {
            failAutomaticDownload(id, "下载未绑定目标版本")
            return
        }
        val file = apkFile()
        validationJob = scope.launch {
            try {
                val (name, size, modified) = withContext(Dispatchers.IO) {
                    val size = file.length()
                    val modified = file.lastModified()
                    val name = SilentApkInstaller.validateDownloaded(context, file, target)
                    check(size == file.length() && modified == file.lastModified()) { "校验时 APK 发生变化" }
                    Triple(name, size, modified)
                }
                if (id != downloadId) return@launch
                // 原子持久化 ready 和结束下载；无用户确认绝不安装。
                check(preferences.edit().putLong(KEY_READY_VERSION, target).putString(KEY_READY_NAME, name)
                    .putLong(KEY_READY_SIZE, size).putLong(KEY_READY_MODIFIED, modified)
                    .remove(KEY_READY_PROMPT_AFTER).remove(KEY_AUTO_FAILED)
                    .putLong(KEY_DOWNLOAD_ID, -1L).commit()) { "无法保存待升级状态" }
                unregisterReceiver()
                Timber.i("AutoUpdate ready id=%d target=%d versionName=%s size=%d", id, target, name, size)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (id == downloadId) failAutomaticDownload(id, error.message ?: "APK 校验失败")
            }
        }
    }

    private fun observeDownloadProgress(cursor: android.database.Cursor, id: Long) {
        if (!automatic) return
        val bytes = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
        val previous = preferences.getLong(KEY_AUTO_LAST_BYTES, -1L)
        val now = System.currentTimeMillis()
        val last = preferences.getLong(KEY_AUTO_LAST_PROGRESS, 0L)
        if (bytes != previous || last <= 0L || now < last) {
            preferences.edit().putLong(KEY_AUTO_LAST_BYTES, bytes).putLong(KEY_AUTO_LAST_PROGRESS, now).apply()
        } else if (AutomaticUpdatePolicy.stalled(last, now)) {
            failAutomaticDownload(id, "30 分钟无下载进度")
        }
    }

    init {
        if (downloadId >= 0) {
            // 先注册再查询，覆盖进程恢复时下载恰好完成、广播已发出的情况。
            registerReceiver()
            handleComplete()
        }
    }

    internal val hasTrackedDownload: Boolean
        get() = downloadId >= 0L

    /** 前台读取进度，系统仍负责后台下载和完成通知。 */
    internal suspend fun downloadProgress(): ApkDownloadProgress? {
        val id = downloadId
        if (id < 0L || isVerifying) return null
        val progress = try {
            withContext(Dispatchers.IO) {
                val cursor = downloadManager().query(DownloadManager.Query().setFilterById(id))
                    ?: return@withContext ApkDownloadProgress()
                cursor.use {
                    if (!it.moveToFirst()) return@use null
                    val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    if (status == DownloadManager.STATUS_SUCCESSFUL || status == DownloadManager.STATUS_FAILED) {
                        return@use null
                    }
                    ApkDownloadProgress(
                        it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                        it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                        paused = status == DownloadManager.STATUS_PAUSED,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.d(e, "无法读取 APK 下载进度")
            ApkDownloadProgress()
        }
        // 同一任务只处理一次。若系统广播延迟，查询到终态也能结束下载流程。
        if (id != downloadId) return null
        if (progress != null) return progress
        handleComplete()
        return if (id == downloadId) ApkDownloadProgress() else null
    }

    fun isDownloading(): Boolean = try {
        tracker.isDownloading()
    } catch (e: Exception) {
        Timber.w(e, "无法查询 APK 下载状态，暂不重复下载")
        true
    }

    internal fun isInstalling(): Boolean =
        Foundation.updateConfig?.silentInstall == true && SilentApkInstaller.isInstalling(context)

    /** 常驻服务也能恢复完成广播丢失的下载任务，不依赖首页打开。 */
    internal fun restoreAutomaticDownload(): Boolean {
        if (isInstalling() || readyUpdate() != null || isVerifying) return true
        if (hasTrackedDownload) {
            if (receiver == null) registerReceiver()
            handleComplete()
            if (hasTrackedDownload || isInstalling() || readyUpdate() != null || isVerifying) return true
        }
        return false
    }

    internal fun startAutomaticDownload(info: UpdateInfo, currentVersion: Long) {
        val target = info.versionCode ?: return
        if (restoreAutomaticDownload()) return
        val now = System.currentTimeMillis()
        if (!AutomaticUpdatePolicy.canAttempt(currentVersion, target,
                preferences.getLong(KEY_AUTO_TARGET, -1L),
                preferences.getLong(KEY_AUTO_ATTEMPT_AT, 0L), now)) {
            Timber.i("AutoUpdate retry_deferred current=%d target=%d", currentVersion, target)
            return
        }
        // 在启动下载前持久化重试节流及目标版本，防止进程重建、失败后连续触发。
        if (!preferences.edit().putLong(KEY_AUTO_TARGET, target)
                .putLong(KEY_AUTO_ATTEMPT_AT, now).remove(KEY_AUTO_FAILED)
                .putLong(KEY_AUTO_LAST_BYTES, -1L).putLong(KEY_AUTO_LAST_PROGRESS, now).commit()) {
            Timber.w("AutoUpdate cannot persist attempt target=%d", target)
            return
        }
        Timber.i("AutoUpdate download_requested current=%d target=%d", currentVersion, target)
        startDownload(info.url.orEmpty(), context.getString(R.string.foundation_update_download_title),
            context.getString(R.string.foundation_update_download_desc, info.versionName.orEmpty()), target)
    }

    fun startDownload(url: String, title: String, description: String, automaticTarget: Long? = null) {
        val previousDownloadId = downloadId
        if (isInstalling() || (if (automaticTarget != null) hasTrackedDownload || readyUpdate() != null else isDownloading())) return
        var enqueuedId = -1L
        try {
            // 同一 URL 可能已换包。手动升级开启新下载，旧任务的完成广播不得再拉起安装。
            pendingInstall.clear()
            if (automaticTarget != null) clearReady()
            if (previousDownloadId >= 0L) tracker.finished(previousDownloadId)
            val oldApk = apkFile()
            check(!oldApk.exists() || oldApk.delete()) { "无法清理上次下载的安装包" }
            val metadata = preferences.edit()
                .putLong(KEY_DOWNLOAD_STARTED_FOR, installedPackageInfo().lastUpdateTime)
            if (automaticTarget != null) metadata.putLong(KEY_DOWNLOAD_TARGET, automaticTarget)
            else metadata.remove(KEY_DOWNLOAD_TARGET)
            if (automaticTarget != null) check(metadata.commit()) { "无法保存下载目标" }
            else metadata.apply()
            val request = DownloadManager.Request(Uri.parse(url))
                .addRequestHeader("Cache-Control", "no-cache")
                .setTitle(title)
                .setDescription(description)
                .setMimeType(APK_MIME)
                .setNotificationVisibility(
                    if (automaticTarget != null && context.checkSelfPermission("android.permission.DOWNLOAD_WITHOUT_NOTIFICATION") ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED) DownloadManager.Request.VISIBILITY_HIDDEN
                    else if (Foundation.updateConfig?.silentInstall == true) DownloadManager.Request.VISIBILITY_VISIBLE
                    else DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, APK_FILE_NAME)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true)
            registerReceiver()
            enqueuedId = downloadManager().enqueue(request)
            if (automaticTarget != null) {
                check(preferences.edit().putLong(KEY_DOWNLOAD_ID, enqueuedId).commit()) { "无法保存下载任务" }
            } else tracker.started(enqueuedId)
            Timber.i("APK download started: id=%d url=%s", downloadId, url)
            toast(context.getString(R.string.foundation_update_downloading))
            handleComplete()
        } catch (e: Exception) {
            unregisterReceiver()
            Timber.e(e, "Failed to start APK download")
            if (automaticTarget != null) failAutomaticDownload(enqueuedId, e.message ?: "下载启动失败")
            else toast(context.getString(R.string.foundation_update_download_failed, e.message))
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
        val completedId = downloadId
        if (completedId < 0L) return
        var terminal = false
        try {
            val cursor = downloadManager().query(DownloadManager.Query().setFilterById(completedId))
            if (cursor == null) {
                if (automatic && AutomaticUpdatePolicy.stalled(
                        preferences.getLong(KEY_AUTO_LAST_PROGRESS, 0L), System.currentTimeMillis())) {
                    failAutomaticDownload(completedId, "系统下载状态持续不可用")
                }
                return
            }
            cursor.use {
                if (!cursor.moveToFirst()) {
                    if (automatic) {
                        failAutomaticDownload(completedId, "系统下载记录丢失")
                        return
                    }
                    terminal = true
                    Timber.w("Download record not found: %d", downloadId)
                    toast(context.getString(R.string.foundation_update_download_failed_generic))
                    return
                }
                val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    if (automatic) {
                        verifyAutomaticDownload(completedId)
                        return
                    }
                    terminal = true
                    pendingInstall.downloaded()
                    if (Foundation.updateConfig?.silentInstall == true) {
                        val file = pendingApkFile()
                        // 静默提交可能立即终止旧进程，先同步结束已完成的下载记录。
                        check(preferences.edit().putLong(KEY_DOWNLOAD_ID, -1L).commit()) {
                            "无法保存下载完成状态"
                        }
                        pendingInstall.clear()
                        if (file != null) SilentApkInstaller.install(context, file)
                        else toast(context.getString(R.string.foundation_update_apk_not_found))
                    } else {
                        pendingApkFile()?.let(::install)
                    }
                } else if (status == DownloadManager.STATUS_FAILED) {
                    val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    if (automatic) {
                        failAutomaticDownload(completedId, "DownloadManager reason=$reason")
                        return
                    }
                    terminal = true
                    Timber.w("Download failed: status=%d reason=%d", status, reason)
                    toast(context.getString(R.string.foundation_update_download_failed_generic))
                } else observeDownloadProgress(cursor, completedId)
            }
        } catch (e: Exception) {
            Timber.e(e, "Error handling download completion")
            if (automatic && completedId == downloadId && AutomaticUpdatePolicy.stalled(
                    preferences.getLong(KEY_AUTO_LAST_PROGRESS, 0L), System.currentTimeMillis())) {
                failAutomaticDownload(completedId, "持续无法查询下载状态")
            }
        } finally {
            // 仍在排队、下载、暂停或查询失败时继续监听，不能丢掉有效任务。
            if (terminal) {
                tracker.finished(completedId)
                unregisterReceiver()
                cleanupPreviousInstallation(context)
            }
        }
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

    private fun install(file: File) {
        if (!file.exists()) {
            toast(context.getString(R.string.foundation_update_apk_not_found))
            return
        }
        try {
            val archive = context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            if (archive == null || archive.packageName != context.packageName) {
                // 无效的包不能继续安装，删除后可重新下载。
                pendingInstall.clear()
                file.delete()
                toast("下载文件无效或包名不匹配，请重新下载")
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                Timber.w("Install unknown apps not allowed, opening settings")
                toast(context.getString(R.string.foundation_update_install_permission))
                pendingInstall.waitingForPermission()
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
            Timber.i("Installing APK: %s, apkVersionCode=%d",
                file.absolutePath, PackageInfoCompat.getLongVersionCode(archive))
            context.startActivity(intent)
        } catch (e: Exception) {
            Timber.e(e, "Failed to install APK")
            toast(context.getString(R.string.foundation_update_install_failed, e.message))
        }
    }

    private fun apkFile() = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), APK_FILE_NAME)

    private fun downloadManager() = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    private fun toast(message: String) {
        if (Foundation.updateConfig?.automaticDownload == true) {
            Timber.i("AutoUpdate %s", message)
        } else {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val PREFS_NAME = "foundation_update"
        private const val KEY_PENDING_INSTALL = "pending_install"
        private const val KEY_DOWNLOAD_ID = "apk_download_id"
        private const val KEY_DOWNLOAD_STARTED_FOR = "apk_download_started_for_install_time"
        private const val KEY_DOWNLOAD_TARGET = "apk_download_target_version"
        private const val KEY_AUTO_TARGET = "auto_attempt_version"
        private const val KEY_AUTO_ATTEMPT_AT = "auto_attempt_at"
        private const val KEY_AUTO_FAILED = "auto_download_failed"
        private const val KEY_AUTO_LAST_BYTES = "auto_download_last_bytes"
        private const val KEY_AUTO_LAST_PROGRESS = "auto_download_last_progress"
        private const val KEY_READY_VERSION = "auto_ready_version"
        private const val KEY_READY_NAME = "auto_ready_name"
        private const val KEY_READY_SIZE = "auto_ready_size"
        private const val KEY_READY_MODIFIED = "auto_ready_modified"
        private const val KEY_READY_PROMPT_AFTER = "auto_ready_prompt_after"
        private const val APK_FILE_NAME = "app_update.apk"
        private const val APK_MIME = "application/vnd.android.package-archive"

        /** 安装成功切换进程后清理上一轮安装包；下载任务仍在跟踪时由任务结束后清理。 */
        fun cleanupPreviousInstallation(context: Context) {
            val app = context.applicationContext
            try {
                val preferences = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                if (preferences.getLong(KEY_DOWNLOAD_ID, -1L) >= 0L) return
                val directory = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return
                val file = File(directory, APK_FILE_NAME)
                val modifiedAt = file.lastModified()
                if (modifiedAt <= 0L) return

                val installedAt = app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
                val startedFor = preferences.getLong(KEY_DOWNLOAD_STARTED_FOR, -1L).takeIf { it >= 0L }
                if (!belongsToPreviousInstallation(startedFor, installedAt, modifiedAt)) return
                if (file.delete()) {
                    preferences.edit().remove(KEY_PENDING_INSTALL).remove(KEY_DOWNLOAD_STARTED_FOR)
                        .remove(KEY_DOWNLOAD_TARGET).remove(KEY_READY_VERSION).remove(KEY_READY_NAME)
                        .remove(KEY_READY_SIZE).remove(KEY_READY_MODIFIED).remove(KEY_READY_PROMPT_AFTER)
                        .remove(KEY_AUTO_FAILED).apply()
                    Timber.i("已清理上次安装下载的 APK")
                } else {
                    Timber.w("清理上次安装包失败，将在下次启动时重试")
                }
            } catch (e: Exception) {
                Timber.w(e, "清理上次安装包失败")
            }
        }
    }
}
