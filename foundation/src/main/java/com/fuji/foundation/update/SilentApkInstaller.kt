package com.fuji.foundation.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.content.pm.PackageInfoCompat
import com.fuji.foundation.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.security.MessageDigest

/** 平台签名宿主专用。直接使用系统 Session，避免 SDK 隐式弹出安装确认页。 */
internal object SilentApkInstaller {
    private const val PERMISSION = "android.permission.INSTALL_PACKAGES"
    private const val PREFS = "foundation_silent_update"
    private const val SESSION = "session"
    private const val PREVIOUS_INSTALL = "previous_install"
    private const val EXPECTED_VERSION = "expected_version"
    private const val STARTED_AT = "started_at"
    private const val TIMEOUT_MS = 15 * 60 * 1000L
    internal const val ACTION_RESULT = "com.fuji.foundation.action.SILENT_UPDATE_RESULT"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var preparing = false

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun installer(context: Context) = context.packageManager.packageInstaller

    fun isInstalling(context: Context): Boolean {
        if (preparing) return true
        val record = prefs(context)
        val id = record.getInt(SESSION, -1)
        if (id < 0) return false
        // 超时后解除按钮锁定并废弃旧 Session，避免丢失系统回调后永远无法升级。
        val age = System.currentTimeMillis() - record.getLong(STARTED_AT, 0)
        if (age in 0L..TIMEOUT_MS) return true
        fail(context, id, "安装超时，请重试")
        return false
    }

    fun install(context: Context, file: File, expectedVersion: Long? = null) {
        val app = context.applicationContext
        if (isInstalling(app)) return
        preparing = true
        scope.launch {
            var id = -1
            try {
                check(app.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED) {
                    "车机未获得静默安装权限"
                }
                val current = installedPackage(app)
                val archive = validateArchive(app, file, expectedVersion, current)
                val version = PackageInfoCompat.getLongVersionCode(archive)
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(app.packageName)
                    setSize(file.length())
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                }
                id = installer(app).createSession(params)
                Timber.i("SilentUpdate session_created id=%d targetVersion=%d", id, version)
                // 先落盘，旧进程可在 commit 后立即被杀；新进程靠广播判定安装成功。
                check(prefs(app).edit().putInt(SESSION, id)
                    .putLong(PREVIOUS_INSTALL, current.lastUpdateTime)
                    .putLong(EXPECTED_VERSION, version)
                    .putLong(STARTED_AT, System.currentTimeMillis()).commit()) {
                    "无法保存升级状态"
                }
                installer(app).openSession(id).use { session ->
                    session.openWrite("base.apk", 0, file.length()).use { output ->
                        file.inputStream().use { it.copyTo(output) }
                        session.fsync(output)
                    }
                    val intent = Intent(app, SilentUpdateReceiver::class.java).setAction(ACTION_RESULT)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                    val sender = PendingIntent.getBroadcast(app, id, intent, flags).intentSender
                    Timber.i("SilentUpdate commit id=%d targetVersion=%d", id, version)
                    session.commit(sender)
                }
            } catch (e: Exception) {
                Timber.e(e, "SilentUpdate submit_failed id=%d", id)
                fail(app, id, e.message ?: "静默安装失败")
            } finally {
                preparing = false
            }
        }
    }

    fun onResult(context: Context, intent: Intent) {
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (id < 0 || prefs(context).getInt(SESSION, -1) != id) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        Timber.i("SilentUpdate result id=%d status=%d detail=%s", id, status, detail)
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> onReplaced(context)
            PackageInstaller.STATUS_PENDING_USER_ACTION -> fail(context, id, "系统要求手动确认，静默升级未完成")
            else -> fail(context, id, detail.ifBlank { "系统安装失败（$status）" })
        }
    }

    /** 同时接收安装结果和包替换广播；只有真实覆盖自身后才拉起，持久化状态保证两条路径去重。 */
    fun onReplaced(context: Context) {
        val record = prefs(context)
        val id = record.getInt(SESSION, -1)
        if (id < 0) return
        val current = installedPackage(context)
        val version = PackageInfoCompat.getLongVersionCode(current)
        if (!SilentInstallPolicy.isReplacement(
                record.getLong(PREVIOUS_INSTALL, -1), current.lastUpdateTime,
                record.getLong(EXPECTED_VERSION, -1), version,
            )) return
        if (!record.edit().clear().commit()) {
            Timber.e("SilentUpdate cannot claim replacement id=%d", id)
            return
        }
        Timber.i("SilentUpdate replacement_confirmed id=%d version=%d", id, version)
        ApkDownloadManager.cleanupPreviousInstallation(context)
        try {
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?: error("找不到应用首页")
            context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(SilentUpdateReceiver.EXTRA_RELAUNCHED_AFTER_UPDATE, true))
            Timber.i("SilentUpdate relaunch_requested version=%d", version)
        } catch (e: Exception) {
            Timber.e(e, "SilentUpdate relaunch_failed version=%d", version)
        }
    }

    private fun fail(context: Context, id: Int, message: String) {
        if (id >= 0) {
            runCatching { installer(context).abandonSession(id) }
            if (prefs(context).getInt(SESSION, -1) == id) prefs(context).edit().clear().commit()
        }
        Timber.w("SilentUpdate failed id=%d message=%s", id, message)
        // 用户确认后的安装失败需要反馈；不自动提交下一次安装。
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, context.getString(R.string.foundation_update_install_failed, message),
                Toast.LENGTH_LONG).show()
        }
    }

    /** 完成下载时预校验；真正安装时再次校验，防止等待期间文件变化。 */
    internal fun validateDownloaded(context: Context, file: File, expectedVersion: Long): String =
        validateArchive(context, file, expectedVersion, installedPackage(context))
            .versionName.orEmpty().ifBlank { expectedVersion.toString() }

    private fun validateArchive(
        context: Context, file: File, expectedVersion: Long?, current: PackageInfo,
    ): PackageInfo {
        check(file.isFile && file.length() > 0L) { "安装包不存在或为空" }
        val archive = context.packageManager.getPackageArchiveInfo(file.absolutePath, signingFlags())
            ?: error("无法解析安装包")
        val version = PackageInfoCompat.getLongVersionCode(archive)
        if (expectedVersion != null) {
            check(AutomaticUpdatePolicy.matchesArchive(
                PackageInfoCompat.getLongVersionCode(current), expectedVersion, version,
            )) { "自动升级 APK 版本与目标不匹配或不是更高版本" }
        }
        check(SilentInstallPolicy.canInstall(
            context.packageName, archive.packageName,
            PackageInfoCompat.getLongVersionCode(current), version,
            signers(current), signers(archive),
        )) { "安装包包名、版本或签名校验失败" }
        return archive
    }

    @Suppress("DEPRECATION")
    private fun signingFlags(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
        PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    private fun installedPackage(context: Context): PackageInfo =
        context.packageManager.getPackageInfo(context.packageName, signingFlags())

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> {
        val certificates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            info.signingInfo?.apkContentsSigners else info.signatures
        return certificates.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }.toSet()
    }
}

/** 仅由车机 Manifest 注册；显式 PendingIntent 和系统保护广播均不向其他应用开放。 */
class SilentUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        runCatching {
            when (intent.action) {
                SilentApkInstaller.ACTION_RESULT -> SilentApkInstaller.onResult(context, intent)
                Intent.ACTION_MY_PACKAGE_REPLACED -> SilentApkInstaller.onReplaced(context)
            }
        }.onFailure { Timber.e(it, "SilentUpdate receiver_failed") }
    }

    companion object {
        const val EXTRA_RELAUNCHED_AFTER_UPDATE = "com.fuji.foundation.extra.RELAUNCHED_AFTER_UPDATE"
    }
}
